#!/usr/bin/env bash
# wear_voice haptics (v7): recording start fires the ready vibration
# and a tap to stop fires the stopped vibration. The emulator has no
# physical vibrator to feel, so this asserts the cues through the
# app's own logcat lines (tag WearVoiceHaptics, written at the moment
# each VibrationEffect is handed to the Vibrator service) plus the
# unchanged Recording -> tap -> exit flow.
#
# Both entry points share the code path under test: AssistActivity is
# a subclass of MainActivity and recording starts in the same
# startRecording() call; 20-assist-launch.sh proves that entry lands
# in Recording, so the ready cue asserted here covers it.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="com.connor.wearvoice"

adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
adb_e logcat -c >/dev/null 2>&1 || true

e2e_launch "$PKG/.MainActivity"
for i in $(seq 1 20); do
    if e2e_text_on_screen "Recording"; then break; fi
    if e2e_text_on_screen "isn't responding"; then
        e2e_tap_text "Wait" || true
    fi
    sleep 1
done
e2e_assert_text "Recording"
e2e_screenshot 01-recording

# Ready cue must have fired as recording started.
sleep 1
if ! adb_e logcat -d 2>/dev/null | grep -q "WearVoiceHaptics: recordingStarted"; then
    echo "e2e: FAIL - no recordingStarted haptic in logcat after launch" >&2
    exit 1
fi
echo "e2e: recordingStarted haptic logged"

# Record briefly, then tap to stop: stopped cue, then the app exits.
sleep 3
e2e_tap_text "Recording"
sleep 1
if ! adb_e logcat -d 2>/dev/null | grep -q "WearVoiceHaptics: recordingStopped"; then
    echo "e2e: FAIL - no recordingStopped haptic in logcat after stop tap" >&2
    exit 1
fi
echo "e2e: recordingStopped haptic logged"
e2e_screenshot 02-after-stop

echo "haptics OK: recording start -> ready cue, tap to stop -> stopped cue"
