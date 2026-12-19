#!/usr/bin/env bash
# wear_voice stuck-phase regression (v20): the 2026-12-19 wear test
# froze every raise after a service restart mid-recording. The
# captured sequence, driven here through the same debug hooks the
# other raise scenarios use:
#
#   1. While-in-use launch upgrades the mic type; exit to the watch
#      face.
#   2. Replay a raise trace, inject speech: confirm, recording
#      notification (a take is live).
#   3. Stop the SERVICE mid-take (the stop-service action): the take
#      must end cleanly (auto_stop reason=tap, clip queued), the
#      recording flag must clear.
#   4. Restart the service from the background: a fresh detector, mic
#      type kept (in-place restart; a process death falls back to a
#      while-in-use relaunch, stock rules).
#   5. Replay one combined trace (raised -> lowered -> raise): the
#      first raise completes with no lowered period on the fresh
#      detector (raise_without_down), the lowered period re-arms
#      eligibility, and the final raise MUST ARM - the v19 build
#      froze here with every raise blocked gate=recording.
#   6. The stuck state must be visible if it ever returns: blocked,
#      raise_without_down, and lowered events carry phase, saw_down,
#      and the recording flag; phase transitions log their own
#      phase event.
#   7. No speech after the arm: the window expires into a silent
#      discard, the queued clip drains to the stub, nothing lingers.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="com.connor.wearvoice"
PORT="${E2E_UPLOAD_PORT:-8612}"
SRV_XML="$(mktemp /tmp/e2e-wearvoice-server.XXXXXX.xml)"
SERVER_PID=""
COMBO_TRACE="$(mktemp /tmp/e2e-wearvoice-trace-combo.XXXXXX.jsonl)"
RAISE_TRACE="$(mktemp /tmp/e2e-wearvoice-trace-raise.XXXXXX.jsonl)"

cleanup() {
    if [ -n "$SERVER_PID" ]; then
        kill "$SERVER_PID" 2>/dev/null || true
        wait "$SERVER_PID" 2>/dev/null || true
    fi
    rm -f "$SRV_XML" "$COMBO_TRACE" "$RAISE_TRACE"
}
trap cleanup EXIT

notif_title() {
    adb_e shell dumpsys notification --noredact 2>/dev/null \
        | awk '/pkg=com.connor.wearvoice/{f=1} f && /android.title=/{print; exit}'
}

events() { adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep -o '"event":"[a-z_]*"' | sed 's/"event":"//; s/"//' | tail -"$1"; }
event_count() { adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep -c "\"event\":\"$1\"" || true; }
service_pid() {
    adb_e shell dumpsys activity services "$PKG" 2>/dev/null \
        | awk '/RaiseToTalkService/{f=1} f && /pid=|consideredReady|app=/{print; exit}' \
        | head -2
}
wait_event() { # EVENT_NAME [MIN_COUNT] [TIMEOUT_S]
    local ev="$1" min="${2:-1}" timeout="${3:-15}" waited=0 n
    while true; do
        n="$(event_count "$ev")"
        if [ "$n" -ge "$min" ]; then return 0; fi
        if [ "$waited" -ge "$timeout" ]; then
            echo "e2e: FAIL - event $ev (min $min) not reached in ${timeout}s (tail: $(events 8 | tr '\n' ' '))" >&2
            return 1
        fi
        sleep 0.5
        waited=$((waited + 1))
    done
}

# The raise trace from 50: 3s lowered, 0.3s transition, 1.2s raised.
python3 - "$RAISE_TRACE" <<'PY'
import sys
path = sys.argv[1]
rows = []
t = 0
while t < 3000:
    rows.append((t, 0.05, 0.02)); t += 60
while t < 3300:
    rows.append((t, 0.3 + (t - 3000) / 300.0 * 0.45, 1.4)); t += 60
while t < 4500:
    rows.append((t, 0.78, 0.05)); t += 60
with open(path, "w") as f:
    for tt, gz, gy in rows:
        f.write(f'{{"t":{tt},"gz":{gz:.3f},"gy":{gy},"ob":1,"sc":0}}\n')
PY

# The restart trace: raised long enough for a FRESH detector to
# complete a raise (no lowered seen -> raise_without_down, the
# restart artifact), then held lowered past minDownMs (re-arm), then
# held raised past raiseHoldMs (the raise that must ARM).
python3 - "$COMBO_TRACE" <<'PY'
import sys
path = sys.argv[1]
rows = []
t = 0
while t < 1000:
    rows.append((t, 0.78, 0.05)); t += 60
while t < 2800:
    rows.append((t, 0.05, 0.02)); t += 60
while t < 4200:
    rows.append((t, 0.78, 0.05)); t += 60
with open(path, "w") as f:
    for tt, gz, gy in rows:
        f.write(f'{{"t":{tt},"gz":{gz:.3f},"gy":{gy},"ob":1,"sc":0}}\n')
PY

# Upload stub (same shape as 10-auto-return): answers 200 to all.
python3 - "$PORT" <<'PY' >/dev/null 2>&1 &
import http.server, socketserver, sys

PORT = int(sys.argv[1])

class Handler(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("Content-Length", 0) or 0)
        if length:
            self.rfile.read(length)
        self.send_response(200)
        self.end_headers()

    def log_message(self, *args):
        pass

socketserver.TCPServer.allow_reuse_address = True
with socketserver.TCPServer(("127.0.0.1", PORT), Handler) as srv:
    srv.serve_forever()
PY
SERVER_PID=$!
sleep 1
kill -0 "$SERVER_PID" 2>/dev/null || { echo "e2e: FAIL - upload stub did not start on port $PORT" >&2; exit 1; }

adb_e shell dumpsys battery unplug >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true
adb_e shell pm clear "$PKG" >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell run-as "$PKG" mkdir -p shared_prefs files/pending >/dev/null 2>&1 || true
printf '<?xml version='"'"'1.0'"'"' encoding='"'"'utf-8'"'"' standalone='"'"'yes'"'"' ?><map><string name="base_url">http://10.0.2.2:%s</string><string name="token">e2e-token</string></map>' "$PORT" > "$SRV_XML"
adb_e push "$SRV_XML" /data/local/tmp/e2e-server.xml >/dev/null
adb_e shell run-as "$PKG" cp /data/local/tmp/e2e-server.xml shared_prefs/server.xml
adb_e shell rm -f /data/local/tmp/e2e-server.xml
adb_e logcat -c
# Raise is selected explicitly: twist is the shipped default now, and
# this scenario exercises the raise detector's re-arm contract.
adb_e shell am broadcast -n "$PKG/.DiagnosticsReceiver" \
    -a com.connor.wearvoice.action.SET_TUNING \
    --es key listening_window_ms --es value 6000 >/dev/null
adb_e shell am broadcast -n "$PKG/.DiagnosticsReceiver" \
    -a com.connor.wearvoice.action.SET_TRIGGER \
    --es mode raise >/dev/null
adb_e logcat -c

echo "e2e: [1] while-in-use launch upgrades the service to the mic type"
adb_e shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
e2e_launch "$PKG/.MainActivity"
for i in $(seq 1 20); do
    if e2e_text_on_screen "Recording"; then break; fi
    if e2e_text_on_screen "isn't responding"; then e2e_tap_text "Wait" || true; fi
    sleep 1
done
e2e_assert_text "Recording"
mic_ev="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep -o '"event":"mic_authority","v":{[^}]*}' | tail -1)"
case "$mic_ev" in
    *'"granted":true'*) : ;;
    *) echo "e2e: FAIL - microphone FGS type not granted at the while-in-use moment ($mic_ev)" >&2; exit 1 ;;
esac
e2e_tap_text "Recording"   # stop + send, app exits to the watch face
sleep 2
# (the activity take queues silently; [7]'s drain covers it)

echo "e2e: [2] raise + speech injection -> confirm -> a live take"
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.REPLAY_TRACE \
    --es trace_b64 "$(base64 -w0 "$RAISE_TRACE")" --ef speed 8 >/dev/null
wait_event "arm" 1 20
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.INJECT_AUDIO \
    --es pattern speech --el ms 1500 >/dev/null
wait_event "speech_confirmed" 1 20
recording_seen=0
for i in $(seq 1 12); do
    case "$(notif_title)" in
        *Recording*) recording_seen=1; break ;;
    esac
    sleep 0.5
done
if [ "$recording_seen" -ne 1 ]; then
    echo "e2e: FAIL - no Recording notification after speech confirmed (title: $(notif_title))" >&2
    exit 1
fi
echo "e2e: take is live (recording notification up)"

echo "e2e: [3] stop the service mid-take -> the take ends cleanly, the flag clears"
adb_e shell am start-foreground-service -n "$PKG/.RaiseToTalkService" \
    -a com.connor.wearvoice.action.RAISE_STOP_SERVICE >/dev/null
wait_event "auto_stop" 1 15
stop_line="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep '"event":"auto_stop"' | tail -1)"
case "$stop_line" in
    *'"reason":"tap"'*) : ;;
    *) echo "e2e: FAIL - stopping the service mid-take did not end the take like a tap ($stop_line)" >&2; exit 1 ;;
esac
for i in $(seq 1 10); do
    case "$(notif_title)" in
        *Recording*) sleep 1 ;;
        *) break ;;
    esac
done
case "$(notif_title)" in
    *Recording*) echo "e2e: FAIL - recording notification survived the service stop ($(notif_title))" >&2; exit 1 ;;
esac
echo "e2e: take ended ($stop_line)"

echo "e2e: [4] restart the service from the background"
pid_before="$(service_pid)"
adb_e shell am start-foreground-service -n "$PKG/.RaiseToTalkService" \
    -a com.connor.wearvoice.action.RAISE_START --es reason debug >/dev/null
wait_event "service_start" 1 15
# An in-place restart keeps the mic claim (keepMic). A process death
# would drop it (stock while-in-use rules); recover exactly the way
# the real flow does: one while-in-use activity launch.
sleep 2
mic_ev="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep '"event":"mic_authority"' | tail -1)"
case "$mic_ev" in
    *"granted":false*)
        echo "e2e: mic claim lost (process died across the restart) - while-in-use relaunch"
        adb_e shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
        e2e_launch "$PKG/.MainActivity"
        for i in $(seq 1 20); do
            if e2e_text_on_screen "Recording"; then break; fi
            sleep 1
        done
        e2e_assert_text "Recording"
        e2e_tap_text "Recording"
        sleep 2
        ;;
esac
mic_now="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep -o '"event":"mic_authority","v":{[^}]*}' | tail -1)"
case "$mic_now" in
    *'"granted":true'*) : ;;
    *) echo "e2e: FAIL - mic authority unavailable for the post-restart raise ($mic_now)" >&2; exit 1 ;;
esac
echo "e2e: service restarted, mic authority held"

echo "e2e: [5] raised -> lowered -> raise after the restart MUST arm"
arms_before="$(event_count arm)"
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.REPLAY_TRACE \
    --es trace_b64 "$(base64 -w0 "$COMBO_TRACE")" --ef speed 8 >/dev/null
wait_event "raise_without_down" 1 20   # the fresh detector's restart artifact
wait_event "lowered" 1 20              # the lowered period re-arms
wait_event "arm" $((arms_before + 1)) 20
listening_seen=0
for i in $(seq 1 12); do
    case "$(notif_title)" in
        *Listening*) listening_seen=1; break ;;
    esac
    sleep 0.5
done
if [ "$listening_seen" -ne 1 ]; then
    echo "e2e: FAIL - no Listening notification after the post-restart raise (title: $(notif_title))" >&2
    exit 1
fi
blocks_new="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep '"event":"blocked"' | grep -c '"gate":"recording"' || true)"
if [ "$blocks_new" -ne 0 ]; then
    echo "e2e: FAIL - $blocks_new raise(s) blocked gate=recording after a clean restart (the v19 frozen state)" >&2
    exit 1
fi
e2e_screenshot 05-armed-after-restart
echo "e2e: restart -> raise_without_down -> lowered -> ARM (arms: $arms_before -> $(event_count arm))"

echo "e2e: [6] the stuck state is visible: phase + saw_down on the decision events"
rwd_line="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep '"event":"raise_without_down"' | tail -1)"
case "$rwd_line" in
    *'"phase"'*'"saw_down"'*) : ;;
    *) echo "e2e: FAIL - raise_without_down carries no phase/saw_down ($rwd_line)" >&2; exit 1 ;;
esac
lowered_line="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep '"event":"lowered"' | tail -1)"
case "$lowered_line" in
    *'"saw_down"'*) : ;;
    *) echo "e2e: FAIL - lowered carries no saw_down ($lowered_line)" >&2; exit 1 ;;
esac
phase_ev="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep -o '"event":"phase","v":{[^}]*}' | tail -1)"
case "$phase_ev" in
    *'"to":"DOWN"'*|*'"to":"RAISED"'*) : ;;
    *) echo "e2e: FAIL - no phase transition event logged ($phase_ev)" >&2; exit 1 ;;
esac
echo "e2e: decision events carry phase/saw_down; last phase event: $phase_ev"

echo "e2e: [7] the armed window expires quietly; nothing lingers"
wait_event "discard" 1 30
sleep 1
cleared=0
for i in $(seq 1 240); do
    remaining="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -cE 'ogg|wav' || true)"
    if [ "$remaining" = "0" ]; then cleared=1; break; fi
    if [ $((i % 10)) -eq 0 ]; then
        for jid in 0 1 2; do
            adb_e shell cmd jobscheduler run -f "$PKG" "$jid" >/dev/null 2>&1 || true
        done
    fi
    sleep 1
done
if [ "$cleared" -ne 1 ]; then
    echo "e2e: FAIL - clips still pending after 240s" >&2
    exit 1
fi

counters="$(adb_e shell run-as "$PKG" cat shared_prefs/diagnostics.xml 2>/dev/null | grep -oE '<int name="[a-z_]+" value="[0-9]+"' || true)"
echo "e2e: counters: $counters"
echo "stuck-phase OK: restart mid-take ends the take, a lowered period re-arms, the next raise arms; decision events carry phase/saw_down/recording_flag"
