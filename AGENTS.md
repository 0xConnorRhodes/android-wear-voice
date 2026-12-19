# wear-voice agent guide

Wear Voice: a standalone Wear OS app that records a voice clip and
uploads it to a server the owner configures in the app's Settings.
Package `com.connor.wearvoice` (also the applicationId: the install
identity, never changed).

## Layout

```
app/src/main/java/com/connor/wearvoice/
  MainActivity.kt         # recording flow, gestures, settings routing
                          # (AssistActivity subclasses it for the assist entry)
  RaiseToTalkService.kt   # the trigger foreground service (twist and
                          # raise modes): wrist detector, mic while-in-use
                          # rules, pre-speech buffer, voice gate, WAV
                          # recording, notifications
  TwistDetector.kt        # pure wrist-twist state machine (the default
                          # trigger) + the twist take-end policy
  RaiseDetector.kt        # pure raise state machine (selectable trigger)
                          # (orientation, gates)
  VoiceGate.kt            # pure energy VAD: listening window + silence stop
  TuningPrefs.kt          # tunable thresholds, ADB-settable, no rebuild
  RaisePrefs.kt           # the old raise on/off switch; kept as the
                          # migration source for TriggerPrefs
  TriggerPrefs.kt         # the trigger mode: twist (default) / raise / off
  Diagnostics.kt          # event log, counters, sensor-trace ring,
                          # labeled windows (the tuning dataset), export
  WavClipWriter.kt        # streaming PCM WAV writer (raise clips)
  BootReceiver.kt         # restarts the raise service after reboot
  DiagnosticsReceiver.kt  # exported ADB surface: export traces, set
                          # tuning, mark missed (release builds too)
  AssistantServices.kt    # assistant-role plumbing: ACTION_ASSIST activity,
                          # VoiceInteractionService + session, recognizer stub
  VoiceComplicationService.kt  # the snowflake ICON complication entry point
  ClipStore.kt            # the pending queue (files/pending/<id>.ogg or
                          # .wav for raise clips, plus the .recorded_at
                          # stamp sidecar)
  UploadWorker.kt         # WorkManager upload: multipart body builder (pure,
                          # test-pinned), result policy, backoff
  ServerPrefs.kt          # the Settings-stored upload target (base URL +
                          # token, SharedPreferences)
  Haptics.kt              # cue playback, logged under WearVoiceHaptics
  HapticSettings.kt       # cue shapes as data, presets, persistence
  SettingsScreen.kt       # settings UI (server editor with test
                          # connection, cue editor, raise toggle, diagnostics)
app/src/debug/            # debug-only manifest overlay: registers
                          # DebugHooksReceiver (trace replay, audio
                          # injection); release builds never see it
app/src/test/             # Robolectric + JVM tests (incl. the detector,
                          # voice gate, and captured-trace regression
                          # fixtures under resources/)
scripts/android-e2e/wear_voice/  # adb scenarios on a Wear OS emulator
                                 # (50 exercises the raise path, 60 the
                                 # restart-mid-take re-arm contract, both
                                 # through the debug hooks)
scripts/android-e2e/lib.sh       # shared scenario helpers
scripts/bin/run-checks           # push-gate pointer (see below)
```

## Build and verify

- Machine-local build config must exist:
  `~/.config/wear-voice/local.properties` (template:
  `local.properties.example`). The build and the push gate both fail
  closed without it.
- Build: `nix-shell --run './gradlew :app:assembleDebug'` (pins JDK
  17 / platform 35 / build-tools 35.0.0) or a local SDK.
- Unit tests: `./gradlew testDebugUnitTest` (Robolectric; on NixOS
  use the wrapped JDK from /etc/set-environment, a raw temurin store
  path breaks Robolectric).
- E2E: boot a Wear OS emulator, install the APK, run the scripts
  under `scripts/android-e2e/wear_voice/` with ANDROID_SERIAL set.
  `10-auto-return.sh` starts a local HTTP server on the host and
  configures the app toward it (10.0.2.2); no external server is
  involved.

## Invariants worth keeping

- applicationId `com.connor.wearvoice` and the debug keystore are the
  install identity; neither changes casually, or install-over
  updates break.
- No credential, server address, or personal value is baked into the
  build. The upload target lives in ServerPrefs, entered on device.
- The upload worker reads the server config fresh on every attempt;
  clips recorded before a server was configured upload once one is
  saved, without re-enqueueing.
- The settings hold-to-confirm discards the recording it interrupts;
  Done in Settings finishes the activity without starting a
  recording. The same semantics hold when the raise-to-talk UI is
  attached to a service-owned recording: the service discards it,
  never queues it.
- Raise-to-talk never opens the microphone from a pure background
  start: the mic foreground-service type is claimed at while-in-use
  moments (any app activity launch) and kept while the service
  lives. Debug hooks (trace replay, audio injection) are registered
  in the debug manifest only and must never ship in the release.
  Tuning and diagnostics cross ADB through the exported
  DiagnosticsReceiver; it exposes detection controls and traces
  only, never server config or clips.
- version.properties stays untracked (release stamping owns it).

## Push gate

`scripts/bin/run-checks` is a thin pointer to the maintainer's
central pre-push check suite; the global git pre-push hook invokes
it on every push, and it can be run by hand for a full check. It
needs the machine-local build config to exist, same as the build.

## Release flow

Releases are stamped by the maintainer's release script, which
assigns the next version, builds the debug APK, verifies the signing
certificate matches the deployed build, commits the release metadata
(changelog stamp), and ships the APK to this repo's GitHub Releases.
