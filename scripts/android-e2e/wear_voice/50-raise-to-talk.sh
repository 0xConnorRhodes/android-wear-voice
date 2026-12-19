#!/usr/bin/env bash
# wear_voice raise-to-talk (v13): the full raise path, driven through
# the debug-only hooks because stock ADB cannot inject accelerometer
# data or audio on a retail watch:
#
#   1. Launch the app once (complication-tap analog). That is the
#      while-in-use moment that upgrades the raise service to the
#      microphone foreground type. Exit to the watch face.
#   2. Replay a captured-shape sensor trace through the REAL detector
#      input path -> the service must arm, show the listening
#      notification, and NOT steal the foreground.
#   3. Inject synthetic speech into the REAL audio pipeline -> speech
#      confirmed, start haptic, recording notification.
#   4. Injection ends -> trailing silence -> auto stop, end haptic,
#      clip WAV enqueued and uploaded to the local stub (the pending
#      dir empties with the app out of the foreground, same proof
#      shape as 10-auto-return).
#   4b. A long-dictation take: speech past the dictation arm budget
#      graduates it (dictation_armed), a multi-second quiet pause does
#      NOT stop it while the wrist stays raised, the single-pulse
#      warning haptic fires near the end of the long budget, and a
#      replayed wrist lower flips the take to the short budget so it
#      ends on silence. A short false-confirm-shaped take still ends
#      on the short budget (step 3's take, unchanged).
#   5. Replay a raise with the watch off-body -> the detector must
#      BLOCK (not arm), and the next manual app launch must tag the
#      window as a missed trigger.
#   6. Replay a raise that completes with no lowered period before it
#      (arm already up at detector start): it must surface as its own
#      raise_without_down event, arm nothing, record nothing.
#   7. No speech in the window -> silent discard, no clip, no haptic.
#
# Everything observable comes from three surfaces: logcat
# (WearVoiceEvents / WearVoiceHaptics), the notification dumpsys, and
# the app's own diagnostics files via run-as.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="com.connor.wearvoice"
PORT="${E2E_UPLOAD_PORT:-8611}"
SRV_XML="$(mktemp /tmp/e2e-wearvoice-server.XXXXXX.xml)"
SERVER_PID=""
TRACE="$(mktemp /tmp/e2e-wearvoice-trace.XXXXXX.jsonl)"
BLOCKED_TRACE="$(mktemp /tmp/e2e-wearvoice-trace-blocked.XXXXXX.jsonl)"
RAISED_TRACE="$(mktemp /tmp/e2e-wearvoice-trace-raised.XXXXXX.jsonl)"
LOWERED_TRACE="$(mktemp /tmp/e2e-wearvoice-trace-lowered.XXXXXX.jsonl)"

cleanup() {
    if [ -n "$SERVER_PID" ]; then
        kill "$SERVER_PID" 2>/dev/null || true
        wait "$SERVER_PID" 2>/dev/null || true
    fi
    rm -f "$SRV_XML" "$TRACE" "$BLOCKED_TRACE" "$RAISED_TRACE" "$LOWERED_TRACE"
}
trap cleanup EXIT

notif_title() {
    adb_e shell dumpsys notification --noredact 2>/dev/null \
        | awk '/pkg=com.connor.wearvoice/{f=1} f && /android.title=/{print; exit}'
}

events() { adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep -o '"event":"[a-z_]*"' | sed 's/"event":"//; s/"//' | tail -"$1"; }
event_count() { adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep -c "\"event\":\"$1\"" || true; }
# Waits until EVENT has occurred at least MIN times since the logcat
# clear (presence, not recency: a fast replay walks through several
# states between polls).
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

haptic_logs() { adb_e logcat -d -s WearVoiceHaptics:I 2>/dev/null | grep -oE 'recordingStarted|recordingStopped|settingsEntered' | tail -"$1"; }

# A raise trace in the persisted-window JSONL row format: 3s lowered,
# 0.3s transition, 1.2s raised. The [sc] screen flag differs per copy.
gen_trace() { # FILE SC_FLAG
    python3 - "$1" "$2" <<'PY'
import sys
path, ob = sys.argv[1], sys.argv[2]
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
        f.write(f'{{"t":{tt},"gz":{gz:.3f},"gy":{gy},"ob":{ob},"sc":0}}\n')
PY
}
gen_trace "$TRACE" 1
gen_trace "$BLOCKED_TRACE" 0

# An already-raised trace for the raise-without-down case: the
# detector starts with the arm up, so the raise completes with no
# lowered period ever seen. Held for 2s to clear raiseHoldMs.
python3 - "$RAISED_TRACE" <<'PY'
import sys
path = sys.argv[1]
with open(path, "w") as f:
    for t in range(0, 2000, 60):
        f.write(f'{{"t":{t},"gz":0.780,"gy":0.05,"ob":1,"sc":0}}\n')
PY

# A mid-take wrist lower: raised long enough for a fresh detector to
# complete a raise (which logs raise_without_down here, harmless),
# then held lowered past minDownMs so the descent counts as a
# lowering decision. The live session reads that as "wrist down".
python3 - "$LOWERED_TRACE" <<'PY'
import sys
path = sys.argv[1]
rows = []
t = 0
while t < 1200:
    rows.append((t, 0.78, 0.05)); t += 60
while t < 3000:
    rows.append((t, 0.05, 0.02)); t += 60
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

# Pooled AVDs boot reporting charging; the full-screen ChargingActivity
# covers everything (see wear-charging-activity-covers-the-app).
adb_e shell dumpsys battery unplug >/dev/null 2>&1 || true

# Permissions + a fresh app state, server pointed at the stub.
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

# Widen the listening window through the ADB tuning path (this also
# exercises SET_TUNING): the arm-to-inject gap in this scenario must
# fit inside one window. No rebuild involved, by design.
# The trigger mode goes to raise explicitly: twist is the shipped
# default now, and this scenario exercises the raise detector.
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
sleep 2
svc="$(adb_e shell dumpsys activity services "$PKG" 2>/dev/null | grep -c RaiseToTalkService || true)"
if [ "$svc" -eq 0 ]; then
    echo "e2e: FAIL - RaiseToTalkService not running after an activity launch" >&2
    exit 1
fi
# The mic claim outcome is an event: mic_authority granted=true means
# the while-in-use foreground type went through.
mic_ev="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep -o '"event":"mic_authority","v":{[^}]*}' | tail -1)"
echo "e2e: mic claim: $mic_ev"
case "$mic_ev" in
    *'"granted":true'*) : ;;
    *) echo "e2e: FAIL - microphone FGS type not granted at the while-in-use moment ($mic_ev)" >&2; exit 1 ;;
esac
e2e_screenshot 01-while-in-use
e2e_tap_text "Recording"   # stop + send, app exits to the watch face
sleep 2

echo "e2e: [2] raise trace replay -> arm, Listening indicator, no UI theft, quiet discard"
top_before="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 topResumedActivity || true)"
case "$top_before" in
    *"$PKG"*) echo "e2e: FAIL - app still in foreground before the raise test" >&2; exit 1 ;;
esac
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.REPLAY_TRACE \
    --es trace_b64 "$(base64 -w0 "$TRACE")" --ef speed 8 >/dev/null
wait_event "arm" 1 20
# The listening indicator is the service's own notification; the
# foreground must stay wherever it was. No speech is injected here, so
# the window expires into a silent discard.
listening_seen=0
for i in $(seq 1 12); do
    case "$(notif_title)" in
        *Listening*) listening_seen=1; break ;;
    esac
    sleep 0.5
done
if [ "$listening_seen" -ne 1 ]; then
    echo "e2e: FAIL - no Listening notification while the detector listens (title: $(notif_title))" >&2
    exit 1
fi
top_now="$(adb_e shell dumpsys activity activities 2>/dev/null | grep -m1 topResumedActivity || true)"
case "$top_now" in
    *"$PKG"*) echo "e2e: FAIL - arming stole the foreground ($top_now)" >&2; exit 1 ;;
esac
e2e_screenshot 02-listening-no-ui-theft
echo "e2e: listening indicator up, foreground untouched: $top_now"
wait_event "discard" 1 20   # window expired, no speech

echo "e2e: [3] raise + speech injection -> confirm -> Recording indicator -> silence stop"
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.REPLAY_TRACE \
    --es trace_b64 "$(base64 -w0 "$TRACE")" --ef speed 8 >/dev/null
wait_event "arm" 2 20       # second arm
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
e2e_screenshot 03-recording-notification
wait_event "upload_queued" 1 30
haptics="$(haptic_logs 6 | tr '\n' ' ')"
case "$haptics" in
    *recordingStarted*) : ;;
    *) echo "e2e: FAIL - no start haptic after confirm (haptics tail: $haptics)" >&2; exit 1 ;;
esac
case "$haptics" in
    *recordingStopped*) : ;;
    *) echo "e2e: FAIL - no end haptic after auto-stop (haptics tail: $haptics)" >&2; exit 1 ;;
esac
stop_reason="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep '"event":"auto_stop"' | tail -1 | grep -o '"reason":"[a-z_]*"')"
echo "e2e: auto_stop: $stop_reason"
e2e_screenshot 03-confirmed-backgound

echo "e2e: [4b] long dictation: graduation, held pause, warn haptic, wrist lower stops"
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.REPLAY_TRACE \
    --es trace_b64 "$(base64 -w0 "$TRACE")" --ef speed 8 >/dev/null
wait_event "arm" 3 20       # third arm
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.INJECT_AUDIO \
    --es pattern speech --el ms 5000 >/dev/null
wait_event "dictation_armed" 1 20
echo "e2e: take graduated to dictation"
# A quiet pause far past the short budget must NOT stop a dictation
# take while the wrist stays raised. Then speech resets the budget and
# the take keeps going.
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.INJECT_AUDIO \
    --es pattern silence --el ms 6500 >/dev/null
case "$(notif_title)" in
    *Recording*) : ;;
    *) echo "e2e: FAIL - dictation take stopped during the quiet pause (title: $(notif_title))" >&2; exit 1 ;;
esac
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.INJECT_AUDIO \
    --es pattern speech --el ms 1200 >/dev/null
case "$(notif_title)" in
    *Recording*) : ;;
    *) echo "e2e: FAIL - take did not survive the pause plus speech reset (title: $(notif_title))" >&2; exit 1 ;;
esac
echo "e2e: 6.5 s pause held, speech reset accepted"
# Second pause: runs past the warning lead (long budget 8000 - lead
# 1200), so the single-pulse warning fires; still no stop. The moment
# the warning is seen, the wrist lowers (replayed) and the short
# budget must end the take before the long budget can.
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.INJECT_AUDIO \
    --es pattern silence --el ms 7500 >/dev/null
warn_seen=0
for i in $(seq 1 40); do
    if adb_e logcat -d -s WearVoiceHaptics:I 2>/dev/null | grep -q silenceWarning; then
        warn_seen=1
        adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
            -a com.connor.wearvoice.debug.REPLAY_TRACE \
            --es trace_b64 "$(base64 -w0 "$LOWERED_TRACE")" --ef speed 8 >/dev/null
        break
    fi
    case "$(notif_title)" in
        *Recording*) : ;;
        *) echo "e2e: FAIL - dictation take stopped before the warning (title: $(notif_title))" >&2; exit 1 ;;
    esac
    sleep 0.3
done
if [ "$warn_seen" -ne 1 ]; then
    echo "e2e: FAIL - no silence warning haptic before the long budget" >&2
    exit 1
fi
wait_event "lowered" 1 10
wait_event "auto_stop" 2 20   # step 3's short take + this one
stop_line="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep '"event":"auto_stop"' | tail -1)"
case "$stop_line" in
    *'"reason":"silence"'*) : ;;
    *) echo "e2e: FAIL - lowered wrist did not end the take on silence ($stop_line)" >&2; exit 1 ;;
esac
case "$stop_line" in
    *'"budget_ms":1800'*) : ;;
    *) echo "e2e: FAIL - the take did not end on the lowered short budget ($stop_line)" >&2; exit 1 ;;
esac
speech_ms="$(echo "$stop_line" | grep -o '"speech_ms":[0-9]*' | cut -d: -f2)"
if [ -z "$speech_ms" ] || [ "$speech_ms" -lt 2000 ]; then
    echo "e2e: FAIL - long take ended with too little speech evidence (speech_ms=$speech_ms)" >&2
    exit 1
fi
notif_title_after="$(notif_title)"
e2e_screenshot 04b-dictation-stopped
# The clip uploads with the rest (step 4's drain covers both takes).
echo "e2e: dictation take held a 6.5 s pause, warned, then stopped after the wrist lowered (speech_ms=$speech_ms, notif now: $notif_title_after)"

echo "e2e: [4] the clip (WAV) uploaded to the stub in the background"
cleared=0
for i in $(seq 1 240); do
    remaining="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -cE 'ogg|wav' || true)"
    if [ "$remaining" = "0" ]; then cleared=1; break; fi
    # Same WorkManager batching kick as 10-auto-return: the queued
    # upload registers as JobScheduler ids 0..2.
    if [ $((i % 10)) -eq 0 ]; then
        for jid in 0 1 2; do
            adb_e shell cmd jobscheduler run -f "$PKG" "$jid" >/dev/null 2>&1 || true
        done
    fi
    sleep 1
done
if [ "$cleared" -ne 1 ]; then
    echo "e2e: FAIL - raise clip still pending after 240s" >&2
    exit 1
fi
echo "e2e: raise clip delivered and cleared"

echo "e2e: [5] blocked raise (watch off body) + missed tagging on the next manual launch"
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.REPLAY_TRACE \
    --es trace_b64 "$(base64 -w0 "$BLOCKED_TRACE")" --ef speed 8 >/dev/null
wait_event "blocked" 1 20
blocked_rows="$(adb_e shell run-as "$PKG" ls files/diagnostics/windows 2>/dev/null | grep -c blocked || true)"
if [ "$blocked_rows" -eq 0 ]; then
    echo "e2e: FAIL - blocked raise produced no labeled window" >&2
    exit 1
fi
# The manual launch within the missed window must tag it, and the
# recording the launch starts must be unaffected.
adb_e shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
e2e_launch "$PKG/.MainActivity"
for i in $(seq 1 15); do
    if e2e_text_on_screen "Recording"; then break; fi
    sleep 1
done
e2e_assert_text "Recording"
wait_event "missed_tagged" 1 10
e2e_screenshot 04-missed-tagged-manual-recording
e2e_tap_text "Recording"
sleep 2

echo "e2e: [6] raise with no lowered period -> raise_without_down, no arm, no clip"
arms_before="$(event_count arm)"
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.REPLAY_TRACE \
    --es trace_b64 "$(base64 -w0 "$RAISED_TRACE")" --ef speed 8 >/dev/null
wait_event "raise_without_down" 1 20
arms_after="$(event_count arm)"
if [ "$arms_after" != "$arms_before" ]; then
    echo "e2e: FAIL - a raise without a lowered period armed ($arms_before -> $arms_after)" >&2
    exit 1
fi
clips="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -cE 'ogg|wav' || true)"
if [ "$clips" != "0" ]; then
    echo "e2e: FAIL - raise_without_down wrote a clip ($clips)" >&2
    exit 1
fi
echo "e2e: raise_without_down logged, nothing armed, nothing recorded"

echo "e2e: [7] silence-only window -> silent discard (no clip, no haptic)"
haptics_before_count="$(haptic_logs 200 | wc -l)"
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.REPLAY_TRACE \
    --es trace_b64 "$(base64 -w0 "$TRACE")" --ef speed 8 >/dev/null
wait_event "discard" 2 30   # [2] window expiry + [7] second quiet window
sleep 1
clips="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -cE 'ogg|wav' || true)"
if [ "$clips" != "0" ]; then
    echo "e2e: FAIL - a discard wrote a clip ($clips)" >&2
    exit 1
fi
new_haptics="$(haptic_logs 200 | tail -n +$((haptics_before_count + 1)) | tr '\n' ' ')"
case "$new_haptics" in
    *recordingStarted*) echo "e2e: FAIL - discard vibrated" >&2; exit 1 ;;
esac

counters="$(adb_e shell run-as "$PKG" cat shared_prefs/diagnostics.xml 2>/dev/null | grep -oE '<int name="[a-z_]+" value="[0-9]+"' || true)"
echo "e2e: counters: $counters"
echo "raise-to-talk OK: arm -> listen -> confirm -> record -> silence stop -> upload; off-body raise -> missed tag; raise without lowered -> raise_without_down; silent window -> discard"
