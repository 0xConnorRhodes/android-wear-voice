#!/usr/bin/env bash
# wear_voice send-status flow (v2): record a clip, tap to stop, and
# watch the status screen tell the truth. It must stay on Sending
# while THIS clip's upload is in flight (v1 waited a fixed 1.5s,
# checked the shared WorkManager tag once, and showed the offline
# Queued verdict for sends that were merely slow) and land on Sent
# once the live server confirms. The offline Queued wording must
# never appear for an online send. The AVD's mic records silence; the
# server answers an empty transcript with 200, so the worker
# succeeds and the full path is exercised end to end.
#
# Observation method: one uiautomator dump per poll iteration, with
# every state checked against that single dump. Checking states with
# separate e2e_text_on_screen calls costs one dump (1-2.5s on a loaded
# host) per call and can step over a whole state; an earlier version
# of this scenario did exactly that and reported "Sending was never
# observed" for sends that had in fact shown Sending, then Sent. The
# clip is 20s of silence so the in-flight window spans several polls.
# The Sent screen shows for only about 2s, so a dump can still step
# over it; success is then proven deterministically instead: in v2 the
# activity finishes early only on a terminal send outcome, and the
# worker deletes the pending clip file only after the server
# accepts the upload.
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

# Record, then tap to stop and send. The whole screen is the tap
# target while recording. 20s of audio stretches the the transcription service round trip
# so Sending stays up across several dump polls.
sleep 20
e2e_tap_text "Recording"

# Every node text/content-desc of one fresh dump, one per line.
dump_texts() {
    local xml
    xml="$(e2e_dump || true)"
    printf '%s' "$xml" | grep -oE "(text|content-desc)=(\"[^\"]*\"|'[^']*')" \
        | sed -E "s/^[^=]+=//; s/^\"//; s/\"\$//; s/^'//; s/'\$//" || true
}

seen_sending=0
seen_sent=0
completed=0
for i in $(seq 1 45); do
    texts="$(dump_texts)"
    if printf '%s' "$texts" | grep -qF "$OFFLINE_WORDING"; then
        echo "e2e: FAIL - offline Queued wording shown for an online send" >&2
        e2e_screenshot 02-queued-bad
        exit 1
    fi
    if printf '%s' "$texts" | grep -qx "Problem"; then
        echo "e2e: FAIL - Error state shown for a send the server should accept" >&2
        exit 1
    fi
    if printf '%s' "$texts" | grep -qx "Sending"; then
        if [ "$seen_sending" -eq 0 ]; then
            e2e_screenshot 02-sending
        fi
        seen_sending=1
    fi
    if printf '%s' "$texts" | grep -qx "Sent"; then
        seen_sent=1
        e2e_screenshot 03-sent
        completed=1
        break
    fi
    # No terminal state in this dump. If the activity has already
    # finished after Sending was seen, the send completed inside one
    # dump interval; the clip-store check below proves which outcome.
    top="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity' || true)"
    case "$top" in
        *"$PKG"*) ;;
        *)
            if [ "$seen_sending" -eq 1 ]; then
                completed=1
                break
            fi
            ;;
    esac
    sleep 0.2
done

if [ "$seen_sending" -ne 1 ]; then
    echo "e2e: FAIL - Sending was never observed while the upload was in flight" >&2
    exit 1
fi
if [ "$completed" -ne 1 ]; then
    echo "e2e: FAIL - send never reached a terminal state" >&2
    exit 1
fi

# The worker deletes the pending clip only on server success.
# A rejected (4xx) or still-queued send leaves the .ogg in place.
remaining="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -c 'ogg' || true)"
if [ "$remaining" != "0" ]; then
    echo "e2e: FAIL - pending clip still on the watch after the send (ogg count=$remaining)" >&2
    exit 1
fi

echo "status flow OK: Recording -> Sending (held in flight) -> sent and cleared (sent_screen_seen=$seen_sent)"
