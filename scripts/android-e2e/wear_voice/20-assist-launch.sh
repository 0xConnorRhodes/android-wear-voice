#!/usr/bin/env bash
# wear_voice assistant entry (v6): the app registers as a candidate
# default digital assistant. Two entry facts are asserted here:
#
# 1. Firing the system assist intent (android.intent.action.ASSIST,
#    what the recents-key long press sends to the default assistant)
#    lands in the recording flow, same as a complication tap.
# 2. PackageManager state on the device shows the ACTION_ASSIST
#    activity and the VoiceInteractionService, i.e. the manifest the
#    default-apps picker and the assistant role enumerate.
#
# What this cannot prove: that the watch's Settings picker lists the
# app (the picker UI is a system app surface, checked by hand on the
# real watch) and that a physical long press routes here once the app
# is selected as default assistant. Those are verified on hardware.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="com.connor.wearvoice"

adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true

# Manifest facts, straight from the installed package.
pkg_dump="$(adb_e shell dumpsys package "$PKG")"
echo "$pkg_dump" | grep -q "android.intent.action.ASSIST" || {
    echo "e2e: FAIL - no ACTION_ASSIST handler in dumpsys package" >&2
    exit 1
}
echo "$pkg_dump" | grep -q "android.service.voice.VoiceInteractionService" || {
    echo "e2e: FAIL - no VoiceInteractionService in dumpsys package" >&2
    exit 1
}
echo "e2e: manifest carries ACTION_ASSIST activity and VoiceInteractionService"

# The assist intent opens the recording flow.
adb_e shell am start -a android.intent.action.ASSIST >/dev/null
for i in $(seq 1 20); do
    if e2e_text_on_screen "Recording"; then break; fi
    if e2e_text_on_screen "isn't responding"; then
        e2e_tap_text "Wait" || true
    fi
    sleep 1
done
e2e_assert_text "Recording"
e2e_screenshot 01-assist-recording

top="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity' || true)"
case "$top" in
    *"$PKG"*) ;;
    *)
        echo "e2e: FAIL - assist intent did not foreground the app; top: $top" >&2
        exit 1
        ;;
esac

echo "assist-launch OK: ACTION_ASSIST -> Recording screen, app in foreground"
