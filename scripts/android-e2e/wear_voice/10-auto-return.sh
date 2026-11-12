#!/usr/bin/env bash
# wear_voice auto-return flow (v3): record a clip, tap to stop, and the
# app must leave the foreground immediately - the watch face comes back
# with no crown press - while the upload queue finishes the send with
# the activity gone. The v2 flow kept a Sending/Sent status screen up
# (up to ~90s) and only finished after the send resolved; v3 finishes
# the instant the clip is enqueued, so the assertions here are about
# exit speed and background completion, not on-screen states.
#
# Observation method: topResumedActivity (dumpsys) owns "is the app in
# front", polled fast right after the tap; uiautomator dumps are too
# slow (1-2.5s each) to catch a sub-second exit. Background completion
# is proven deterministically: the worker deletes the pending clip file
# only after the server accepts the upload (2xx), and the AVD's mic
# records silence whose transcript the server answers 200 - so a
# vanished .ogg under files/pending after the app is gone means the
# queue ran to the server with no UI. Recording is only ~4s: no status
# screen exists anymore, so nothing needs a stretched in-flight window.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="com.connor.wearvoice"

# Mic permission up front so the launch goes straight to Recording.
adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true

e2e_launch "$PKG/.MainActivity"
# Cold boots can park a "System UI isn't responding" dialog over the
# app; tap Wait whenever it is up (pattern from launcher 01).
for i in $(seq 1 20); do
    if e2e_text_on_screen "Recording"; then break; fi
    if e2e_text_on_screen "isn't responding"; then
        e2e_tap_text "Wait" || true
    fi
    sleep 1
done
e2e_assert_text "Recording"
e2e_screenshot 01-recording

# Record briefly, then tap to stop and send. The whole screen is the
# tap target while recording.
sleep 4
e2e_tap_text "Recording"

# The app must leave the foreground on its own, fast. Poll the resumed
# activity; the exit is a finish() issued right after enqueue, so it
# should land well inside a second.
app_gone_at=""
for i in $(seq 1 25); do
    top="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity' || true)"
    case "$top" in
        *"$PKG"*) sleep 0.2 ;;
        *)
            app_gone_at="$i"
            echo "e2e: app left foreground after ~$((i * 2))00ms; top is now: $top"
            break
            ;;
    esac
done
if [ -z "$app_gone_at" ]; then
    echo "e2e: FAIL - app still in foreground after the stop tap; no auto-exit" >&2
    e2e_screenshot 02-still-foreground
    exit 1
fi
e2e_screenshot 02-after-stop

# With the activity gone, the queue must still deliver. The worker
# deletes the clip only on server success, so an empty pending dir
# proves the enqueued work ran to the server in the background.
cleared=0
for i in $(seq 1 90); do
    remaining="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -c 'ogg' || true)"
    if [ "$remaining" = "0" ]; then
        cleared=1
        break
    fi
    sleep 1
done
if [ "$cleared" -ne 1 ]; then
    echo "e2e: FAIL - pending clip still on the watch 90s after exit (ogg count=$remaining)" >&2
    exit 1
fi

echo "auto-return OK: tap -> app exited to launcher in ~$((app_gone_at * 2))00ms -> clip uploaded in background and cleared"
