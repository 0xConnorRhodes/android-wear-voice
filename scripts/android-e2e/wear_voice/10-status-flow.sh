#!/usr/bin/env bash
# wear_voice send-status flow (v2): record a short clip, tap to stop,
# and watch the status screen tell the truth. It must stay on Sending
# while the upload is in flight (v1 rendered a Queued verdict after a
# fixed 1.5s even for sends that then succeeded) and land on Sent once
# the live server confirms. The offline Queued wording must never
# appear for an online send. The AVD's mic records silence; the
# server answers an empty transcript with 200, so the worker
# succeeds and the full path is exercised end to end.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="com.connor.wearvoice"
OFFLINE_WORDING="It will send when a network is available"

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

# Record a few seconds, then tap to stop and send. The whole screen
# is the tap target while recording.
sleep 4
e2e_tap_text "Recording"

# Poll tightly: Sending must be observed while the upload is in
# flight, and the offline wording must never show for this send.
seen_sending=0
for i in $(seq 1 30); do
    if e2e_text_on_screen "$OFFLINE_WORDING"; then
        echo "e2e: FAIL - offline Queued wording shown for an online send" >&2
        e2e_screenshot 02-queued-bad
        exit 1
    fi
    if e2e_text_on_screen "Sending"; then
        if [ "$seen_sending" -eq 0 ]; then
            e2e_screenshot 02-sending
        fi
        seen_sending=1
        continue
    fi
    if e2e_text_on_screen "Sent"; then break; fi
    sleep 0.3
done
if [ "$seen_sending" -ne 1 ]; then
    echo "e2e: FAIL - Sending was never observed while the upload was in flight" >&2
    exit 1
fi

# The server confirms (the transcription service round trip on an empty transcript
# returns 200); the screen must land on Sent, not Queued.
e2e_wait_text "Sent" 60
e2e_screenshot 03-sent

# After Sent the app closes itself (~2s). Give it a moment, then the
# status screen (and any Queued wording) must be gone.
sleep 4
if e2e_text_on_screen "Queued"; then
    echo "e2e: FAIL - app still shows Queued after a confirmed send" >&2
    exit 1
fi
echo "status flow OK: Recording -> Sending (held in flight) -> Sent"
