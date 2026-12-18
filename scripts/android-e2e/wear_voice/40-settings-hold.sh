#!/usr/bin/env bash
# wear_voice settings hold (v8): the recording screen's hold-to-confirm
# circular fill is the only door into Settings.
#
# Asserted here:
# 1. A SHORT hold (~0.8s press at screen center via input swipe) does
#    NOT open Settings and does NOT stop the recording: the app is
#    still on the Recording screen afterward, and no settingsEntered
#    haptic was logged.
# 2. A LONG hold (>=3s, input swipe with a 3.4s duration) fires the
#    fixed triple settingsEntered cue, DISCARDS the clip (logcat
#    recordingDiscarded, and no pending .ogg is left queued), and
#    opens the Settings home (Start cue / End cue rows visible).
# 3. In Settings: opening Start cue, tapping the Long preset saves it
#    (asserted in shared_prefs/haptics.xml, not by screenshot) and
#    plays a preview (logcat). Back returns home; Done exits the app
#    to the launcher like the v3 stop flow.
#
# Holds are synthesized with `input swipe x y x y <ms>`: a zero-distance
# swipe is a stationary press for its duration. The emulator has no
# physical vibrator, so cues are asserted through the app's
# WearVoiceHaptics logcat lines, same as 30-haptics.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="com.connor.wearvoice"

adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
# Start from the exact v7 defaults: no saved haptic prefs, and an
# empty pending dir so the discard assertion below only sees this
# scenario's own clip (earlier scenarios' queued leftovers would
# otherwise read as a discard failure).
adb_e shell run-as "$PKG" rm -f shared_prefs/haptics.xml >/dev/null 2>&1 || true
adb_e shell run-as "$PKG" find files/pending -type f -delete >/dev/null 2>&1 || true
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

# Screen center from the live display size.
size="$(adb_e shell wm size 2>/dev/null | grep -oE '[0-9]+x[0-9]+' | head -1)"
sw="${size%x*}"; sh="${size#*x}"
cx=$((sw / 2)); cy=$((sh / 2))
echo "e2e: display ${sw}x${sh}, hold point ${cx},${cy}"

# Record a few seconds so there is a real clip to discard later.
sleep 3

# --- 1. Short hold: fill retracts, recording untouched. ---
adb_e shell input swipe "$cx" "$cy" "$cx" "$cy" 800
sleep 2
e2e_assert_text "Recording"
if e2e_text_on_screen "Start cue"; then
    echo "e2e: FAIL - short hold opened Settings" >&2
    exit 1
fi
if adb_e logcat -d 2>/dev/null | grep -q "WearVoiceHaptics: settingsEntered"; then
    echo "e2e: FAIL - short hold fired the settingsEntered cue" >&2
    exit 1
fi
e2e_screenshot 02-short-hold-still-recording
echo "e2e: short hold left the recording untouched"

# --- 2. Long hold: triple cue, clip discarded, Settings opens. ---
adb_e shell input swipe "$cx" "$cy" "$cx" "$cy" 3400
# The v13 settings home carries Raise-to-talk and Diagnostics rows
# above Server, so the cue rows sit below the fold; scroll them into
# reach (same discipline as the Done seek below).
for i in $(seq 1 5); do
    if e2e_text_on_screen "Start cue"; then break; fi
    adb_e shell input swipe 192 300 192 80 400
    sleep 1
done
e2e_wait_text "Start cue" 20
e2e_screenshot 03-settings-home

sleep 1
if ! adb_e logcat -d 2>/dev/null | grep -q "WearVoiceHaptics: settingsEntered"; then
    echo "e2e: FAIL - no settingsEntered haptic in logcat after long hold" >&2
    exit 1
fi
if ! adb_e logcat -d 2>/dev/null | grep -q "WearVoiceHaptics: recordingDiscarded"; then
    echo "e2e: FAIL - no recordingDiscarded line in logcat after long hold" >&2
    exit 1
fi
remaining="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -c 'ogg' || true)"
if [ "$remaining" != "0" ]; then
    echo "e2e: FAIL - discarded clip still pending (ogg count=$remaining)" >&2
    exit 1
fi
echo "e2e: long hold fired the triple cue, discarded the clip, opened Settings"

# --- 3. Settings: edit Start cue, then Done exits. ---
e2e_tap_text "Start cue"
e2e_wait_text "Off" 15
# Presets and Preview sit low on a round screen; swipe up until
# Preview is reachable (a dump can carry off-screen nodes, so the
# swipe loop is what guarantees the later taps land on real pixels).
found=0
for i in $(seq 1 5); do
    if e2e_text_on_screen "Preview"; then found=1; break; fi
    adb_e shell input swipe 192 300 192 80 400
    sleep 1
done
if [ "$found" -ne 1 ]; then
    echo "e2e: FAIL - Preview never scrolled into reach" >&2
    exit 1
fi
# The swipe loop can overshoot past the preset list; swipe back down
# until Long is in view again.
for i in $(seq 1 4); do
    if e2e_text_on_screen "Long"; then break; fi
    adb_e shell input swipe 192 120 192 300 400
    sleep 1
done
e2e_wait_text "Long" 15
e2e_screenshot 04-start-cue-editor

e2e_tap_text "Long"
sleep 1
prefs="$(adb_e shell run-as "$PKG" cat shared_prefs/haptics.xml 2>/dev/null)"
case "$prefs" in
    *'name="start_pulses" value="1"'*) ;;
    *) echo "e2e: FAIL - start_pulses=1 not saved; prefs: $prefs" >&2; exit 1 ;;
esac
case "$prefs" in
    *'name="start_length_ms" value="120"'*) ;;
    *) echo "e2e: FAIL - start_length_ms=120 not saved; prefs: $prefs" >&2; exit 1 ;;
esac
if ! adb_e logcat -d 2>/dev/null | grep -q "WearVoiceHaptics: preview"; then
    echo "e2e: FAIL - preset tap did not play a preview cue" >&2
    exit 1
fi
e2e_screenshot 05-start-cue-long-selected
echo "e2e: Long preset saved for Start cue and previewed"

# Back sits below Preview; seek it the same way.
for i in $(seq 1 5); do
    if e2e_text_on_screen "Back"; then break; fi
    adb_e shell input swipe 192 300 192 80 400
    sleep 1
done
e2e_tap_text "Back"
# End cue is also below the fold now; seek it.
for i in $(seq 1 5); do
    if e2e_text_on_screen "End cue"; then break; fi
    adb_e shell input swipe 192 300 192 80 400
    sleep 1
done
e2e_wait_text "End cue" 15
# The Server row pushed Done below the fold of the settings home.
for i in $(seq 1 5); do
    if e2e_text_on_screen "Done"; then break; fi
    adb_e shell input swipe 192 300 192 80 400
    sleep 1
done
e2e_tap_text "Done"

app_gone=""
for i in $(seq 1 25); do
    top="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity' || true)"
    case "$top" in
        *"$PKG"*) sleep 0.2 ;;
        *) app_gone=1; break ;;
    esac
done
if [ -z "$app_gone" ]; then
    echo "e2e: FAIL - Done did not exit Settings to the watch face" >&2
    exit 1
fi
e2e_screenshot 06-after-done

# Leave the AVD on defaults for any later scenario.
adb_e shell run-as "$PKG" rm -f shared_prefs/haptics.xml >/dev/null 2>&1 || true

echo "settings-hold OK: short hold ignored, long hold -> Settings, preset saved, Done exits"
