# Wear Voice (Android, Kotlin + Compose)

A standalone Wear OS voice-command recorder (applicationId
`com.connor.wearvoice`, the on-device install identity; it must never
change, or installs stop being updates). A watch-face complication tap
starts recording immediately; tapping again stops, queues the clip,
and returns to the watch face while a background worker uploads it.
The upload target (server URL and token) is entered in the app's
Settings and stored app-privately; nothing is baked into the build.

## What it does

- A snowflake ICON complication (or the launcher, or the system
  assist trigger when the app is the selected digital assistant)
  starts recording OGG/Opus audio right away. The 10-minute cap stops
  and sends automatically.
- A wrist twist is the default trigger: one twist starts recording,
  a second twist stops and sends. The detector runs in the same
  foreground service and looks for a fast rotation about the forearm
  axis (the gravity vector sweeping through the plane perpendicular
  to it), 60 degrees or more within 600 ms, then a settle, with a
  refractory window so one twist cannot fire twice. A take with no
  speech in it is discarded instead of uploaded. The older
  raise-to-talk detector stays selectable in Settings under
  Trigger (twist / raise / off); twist ships as the default and only
  one mode listens at a time.
- A tap stops recording, hands the clip to a WorkManager queue, and
  finishes the activity at once: the watch face comes back with no
  crown press. Clips queue app-privately (`files/pending/<uuid>.ogg`)
  and upload when a network path exists, retrying with backoff; the
  clip id lets the server dedupe retries, and a record-time stamp
  sidecar (`.recorded_at`, written once at record start) travels with
  every attempt as `recorded_at_ms` so the server can deliver clips
  in the order they were spoken.
- The worker uploads each clip to `<server>/wear/voice` as multipart
  form data (the clip id, the audio, and the record-time stamp when
  one exists) plus the `x-wear-token` header. 2xx deletes the clip; 4xx keeps it on disk
  without retrying; 5xx and network errors retry with backoff.
- Haptic cues (recording started, tap to stop, settings entry) work
  eyes-free. The start and end cues are configurable in Settings:
  presets (Off/Short/Medium/Long/Double/Triple) or custom
  pulse/length/gap shapes with a preview. Settings are reached by a
  3-second hold on the recording screen, which discards the recording
  it interrupts; the fill disc grows from the touch point and pulls
  back when released early.
- The Server settings page stores the upload base URL and token
  (SharedPreferences, app-private). With no server configured the app
  records and queues but attempts no upload.
- The screen stays on while recording; the app registers as a
  candidate default digital assistant (ACTION_ASSIST activity plus a
  VoiceInteractionService whose session forwards straight into the
  recording flow).

Standalone watch app: no phone companion.

## Build

JDK 17, Android Gradle Plugin 8.7.3, compileSdk 35, Kotlin 2.0.21 +
Compose. With a local SDK:

    ./gradlew :app:assembleDebug

Or with Nix, which pins the JDK and the SDK pieces:

    nix-shell --run './gradlew :app:assembleDebug'

APK out: `app/build/outputs/apk/debug/app-debug.apk`. Install it on
the watch with `adb install` (Wear OS developer options, Wireless
debugging):

    adb install -r app/build/outputs/apk/debug/app-debug.apk

### Signing

The APK's signing key is the app's install identity: Android refuses
an update signed with a different key. The build reads the keystore
path from a machine-local config that is never committed, so every
build on a machine signs the same way:

1. Copy `local.properties.example` to
   `~/.config/wear-voice/local.properties`.
2. Set `wearvoice.debugKeystore` to your debug keystore (the default
   `~/.android/debug.keystore` is what Android Studio uses). The
   build fails while the file is missing, so a checkout can never
   silently build with the wrong identity.

The version lives in `version.properties` (`versionCode` /
`versionName`), which is deliberately untracked: fresh checkouts
build as version 1, which is fine for local use.

## Configuring uploads

The app uploads to your own server; it ships with none configured.

1. Install and open the app, press and hold the recording screen
   until the fill covers it, then tap Server.
2. Enter your server base URL and a token your server accepts, then
   Save. Recordings POST to `<base>/wear/voice` as multipart form
   data with the token in `x-wear-token`; the server is expected to
   answer 2xx, dedupe on `clip_id`, and order deliveries by
   `recorded_at_ms` when present.

## Tests

    ./gradlew testDebugUnitTest

Robolectric unit tests cover the clip store (queue, record-time
stamps), the upload body's multipart wire format, the server settings
store, the haptic shapes (as plain data), the initial UI state, and
the assistant entry points.

## E2E scenarios

`scripts/android-e2e/wear_voice/` holds adb-driven scenarios for a
Wear OS emulator, sharing `scripts/android-e2e/lib.sh` helpers
(dump-based taps and assertions, screenshots, haptic assertions over
logcat):

- `10-auto-return.sh`: record, tap, the app must leave the foreground
  at once and the queued clip must upload in the background. The
  scenario starts its own local HTTP server on the host (the emulator
  reaches it at 10.0.2.2), points the app's Server settings at it,
  and proves the send by the pending clip file disappearing.
- `20-assist-launch.sh`: the manifest registers the assist entry
  points, and firing the system assist intent lands in recording.
- `30-haptics.sh`: recording start and stop-tap cues fire (asserted
  through the app's logcat lines; emulators have no vibrator).
- `40-settings-hold.sh`: the hold-to-confirm door (short holds do
  nothing, the 3-second hold discards and opens Settings) and preset
  editing persisted to shared_prefs.

Run one against a booted emulator with the APK installed:

    ANDROID_SERIAL=emulator-5554 \
      bash scripts/android-e2e/wear_voice/10-auto-return.sh

## Licence

MIT. See [LICENSE](LICENSE).

## Settings import over ADB

The same settings bundle the in-app import takes (Settings > Import
settings) can be applied over adb, so a script or agent can bootstrap a
fresh install without touching the screen. Two surfaces, both explicit
component only (no intent filters):

```sh
# silent path (needs the one-time grant; result bundle + logcat):
adb shell content call --uri content://com.connor.wearvoice.adbimport \
    --method import --arg "$(cat settings-blob.json)"

# or the approval screen (field names only, one Import tap):
adb shell am start -n com.connor.wearvoice/.AdbImportActivity \
    --es content "$(cat settings-blob.json)"

adb logcat -d -s AdbSettingsImport
```

(The blob is passed as one device-side command with the JSON in single
quotes; `--es path /path/on/device` also works when the file is
somewhere the app can read — its own dirs only, on modern Android.)

How it stays safe:

- Only the adb shell (or root) can reach the silent path: a provider
  call carries the sender's Binder uid, and the provider refuses every
  other caller outright, so no other app on the device can trigger an
  import, silently or with a tap.
- The silent path additionally needs the one-time grant: "Allow future
  ADB imports without asking" on the approval screen (or Allow/Revoke
  in the import section), flipped in person once. Without it the
  provider refuses with `reason=needs_grant`, and the screen always
  shows the field-names-only summary and the same one approval tap as
  the in-app import — an activity cannot verify who started it, so
  the tap is the gate there.
- Values never reach the screen or the log: summaries name fields,
  results name sections plus the raw probe outcome (OK (HTTP 200) or
  the same error the section's own Test connection button shows).
  A malformed file's error is shown raw on screen; the logcat line
  carries the reason only.
- After applying, the filled sections are probed exactly like the
  in-app import and the raw outcomes are shown; the content call
  returns `result=applied|rejected`, `reason=…`, `fields=…` (sorted),
  and `test.<section>=ok|fail`, and logcat carries `RESULT APPLIED
  fields=…`, `TEST <section> ok|fail`, and `RESULT REJECTED reason=…`
  under the `AdbSettingsImport` tag for scripts to read.

Threat model, plainly: ADB access on an unlocked, authorized device is
already game over for anything on it, so the gate is not against adb
itself — it is against every other app on the device (which can never
reach this surface) and against a rogue adb host applying settings
silently (which needs the one-time grant, granted on the screen, in
person). Rotate a token, revoke the grant, and a stale host is back to
needing the tap.

