#!/usr/bin/env bash
# wear_voice twist toggle: the wrist-twist trigger end to end, driven
# through the debug-only hooks because stock ADB cannot inject gyro,
# gravity, or audio:
#
#   1. Launch the app once (the while-in-use moment that grants the
#      microphone foreground type). Exit via tap.
#   2. Replay a twist trace through the REAL detector input path -> a
#      twist_detected event with action=start, the recording starts
#      with no voice gate (twist_record_start), start haptic,
#      Recording notification.
#   3. Inject synthetic speech, then a 4 s quiet pause: the pause must
#      NOT end the take (silence is only the long safety budget in
#      twist mode; the old short auto-stop is gone).
#   4. A second twist replay -> action=stop, auto_stop reason=twist,
#      end haptic, WAV clip queued and uploaded to the local stub
#      (pending dir empties, same proof shape as 10-auto-return).
#   5. Twist with no speech at all -> a third twist ends it as a
#      silent discard (reason=no_speech), no upload, no end haptic.
#   6. A legacy raise-shaped trace (magnitude-only rows, no gyro
#      vector) must not fire the twist detector.
#
# Everything observable comes from three surfaces: logcat
# (WearVoiceEvents / WearVoiceHaptics), the notification dumpsys, and
# the app's own diagnostics files via run-as.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="com.connor.wearvoice"
PORT="${E2E_UPLOAD_PORT:-8613}"
SRV_XML="$(mktemp /tmp/e2e-wearvoice-server.XXXXXX.xml)"
SERVER_PID=""
TWIST_A="$(mktemp /tmp/e2e-twist-a.XXXXXX.jsonl)"
TWIST_B="$(mktemp /tmp/e2e-twist-b.XXXXXX.jsonl)"
LEGACY_RAISE="$(mktemp /tmp/e2e-legacy-raise.XXXXXX.jsonl)"

cleanup() {
    if [ -n "$SERVER_PID" ]; then
        kill "$SERVER_PID" 2>/dev/null || true
        wait "$SERVER_PID" 2>/dev/null || true
    fi
    rm -f "$SRV_XML" "$TWIST_A" "$TWIST_B" "$LEGACY_RAISE"
}
trap cleanup EXIT

notif_title() {
    adb_e shell dumpsys notification --noredact 2>/dev/null \
        | awk '/pkg=com.connor.wearvoice/{f=1} f && /android.title=/{print; exit}'
}

events() { adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep -o '"event":"[a-z_]*"' | sed 's/"event":"//; s/"//' | tail -"$1"; }
event_count() { adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep -c "\"event\":\"$1\"" || true; }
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

replay() { # FILE
    adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
        -a com.connor.wearvoice.debug.REPLAY_TRACE \
        --es trace_b64 "$(base64 -w0 "$1")" --ef speed 8 >/dev/null
}

# A twist trace: 500 ms still, one 250 ms stroke about the x axis at
# 7 rad/s (100 degrees, gravity sweeping the y-z plane with it), then
# 550 ms of settle. Rows carry the full gyro vector; gz is the
# gravity z fraction the replay path rebuilds the gravity vector from.
gen_twist() { # FILE SIGN
    python3 - "$1" "$2" <<'PY'
import sys, math
path, sign = sys.argv[1], float(sys.argv[2])
rows = []
t = 0
while t < 500:
    rows.append((t, -1.0, 0.0, 0.0)); t += 20
peak = 7.0 * sign
total = peak * 0.25
elapsed = 0
while elapsed < 250:
    face = total * (elapsed / 250.0)
    rows.append((t, -math.cos(face), peak, 0.0)); elapsed += 20; t += 20
while t < 1300:
    rows.append((t, -math.cos(total), 0.0, 0.0)); t += 20
with open(path, "w") as f:
    for tt, gz, wx, wy in rows:
        f.write(f'{{"t":{tt},"gz":{gz:.3f},"gy":{abs(wx):.2f},"ob":1,"sc":0,"wx":{wx:.2f},"wy":{wy:.2f},"wz":0.0}}\n')
PY
}
gen_twist "$TWIST_A" 1
gen_twist "$TWIST_B" -1

# A legacy raise-shaped trace: magnitude-only rows (gy, no wx/wy/wz),
# exactly what older builds captured. No axis, so it must never look
# like a twist.
python3 - "$LEGACY_RAISE" <<'PY'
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

# Permissions + a fresh app state, server pointed at the stub. After a
# clear there are no trigger prefs and no raise prefs, so the shipped
# default applies: twist.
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

echo "e2e: [1] while-in-use launch grants the mic type (fresh install defaults to twist trigger)"
adb_e shell settings put system screen_off_timeout 600000 >/dev/null 2>&1 || true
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
mic_ev="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep -o '"event":"mic_authority","v":{[^}]*}' | tail -1)"
echo "e2e: mic claim: $mic_ev"
case "$mic_ev" in
    *'"granted":true'*) : ;;
    *) echo "e2e: FAIL - microphone FGS type not granted at the while-in-use moment ($mic_ev)" >&2; exit 1 ;;
esac
e2e_screenshot 01-while-in-use
e2e_tap_text "Recording"   # stop + send, app exits to the watch face
sleep 2
adb_e logcat -c

echo "e2e: [2] twist replay -> recording starts with no voice gate"
replay "$TWIST_A"
wait_event "twist_detected" 1 20
start_ev="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep '"event":"twist_detected"' | grep '"action":"start"' | tail -1)"
case "$start_ev" in
    *'"action":"start"'*) : ;;
    *) echo "e2e: FAIL - twist_detected did not carry action=start ($start_ev)" >&2; exit 1 ;;
esac
echo "e2e: twist signature: $(echo "$start_ev" | grep -o '"peak_gyro":[0-9.]*\|"angle_deg":[0-9.-]*\|"duration_ms":[0-9]*' | tr '\n' ' ')"
wait_event "twist_record_start" 1 10
recording_seen=0
for i in $(seq 1 12); do
    case "$(notif_title)" in
        *Recording*) recording_seen=1; break ;;
    esac
    sleep 0.5
done
if [ "$recording_seen" -ne 1 ]; then
    echo "e2e: FAIL - no Recording notification after the twist (title: $(notif_title))" >&2
    exit 1
fi
haptics="$(haptic_logs 4 | tr '\n' ' ')"
case "$haptics" in
    *recordingStarted*) : ;;
    *) echo "e2e: FAIL - no start haptic after the twist (haptics tail: $haptics)" >&2; exit 1 ;;
esac
e2e_screenshot 02-twist-started-recording

echo "e2e: [3] speech, then a 4 s quiet pause: the pause must not stop the take"
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.INJECT_AUDIO \
    --es pattern speech --el ms 1500 >/dev/null
sleep 2   # let speech land
adb_e shell am broadcast -n "$PKG/.DebugHooksReceiver" \
    -a com.connor.wearvoice.debug.INJECT_AUDIO \
    --es pattern silence --el ms 4000 >/dev/null
sleep 5   # a short silence budget (1.8 s) would have ended the take here
case "$(notif_title)" in
    *Recording*) : ;;
    *) echo "e2e: FAIL - 4 s pause ended the take; twist takes must run the long budget only (title: $(notif_title))" >&2; exit 1 ;;
esac
echo "e2e: 4 s pause held"

echo "e2e: [4] second twist -> stop, send, upload"
replay "$TWIST_B"
wait_event "twist_detected" 2 20
stop_ev="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep '"event":"twist_detected"' | grep '"action":"stop"' | tail -1)"
case "$stop_ev" in
    *'"action":"stop"'*) : ;;
    *) echo "e2e: FAIL - second twist did not stop the take ($stop_ev)" >&2; exit 1 ;;
esac
wait_event "auto_stop" 1 10
stop_reason="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep '"event":"auto_stop"' | tail -1 | grep -o '"reason":"[a-z_]*"')"
case "$stop_reason" in
    *'"reason":"twist"'*) : ;;
    *) echo "e2e: FAIL - auto_stop reason is not twist ($stop_reason)" >&2; exit 1 ;;
esac
wait_event "upload_queued" 1 15
haptics="$(haptic_logs 8 | tr '\n' ' ')"
case "$haptics" in
    *recordingStopped*) : ;;
    *) echo "e2e: FAIL - no end haptic after the stopping twist (haptics tail: $haptics)" >&2; exit 1 ;;
esac
e2e_screenshot 03-twist-stopped

# The worker deletes the pending WAV only on server success, so an
# empty pending dir proves the upload reached the stub.
cleared=0
for i in $(seq 1 240); do
    remaining="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -c 'wav' || true)"
    if [ "$remaining" = "0" ]; then cleared=1; break; fi
    if [ $((i % 10)) -eq 0 ]; then
        for jid in 0 1 2; do
            adb_e shell cmd jobscheduler run -f "$PKG" "$jid" >/dev/null 2>&1 || true
        done
    fi
    sleep 1
done
if [ "$cleared" -ne 1 ]; then
    echo "e2e: FAIL - twist clip still pending 240s after the stop (wav count=$remaining)" >&2
    exit 1
fi
echo "e2e: twist clip uploaded to the stub and cleared"

echo "e2e: [5] twist with no speech -> next twist discards silently"
adb_e logcat -c   # events and haptics from the step 4 stop must not leak into this check
auto_stops_before="$(event_count auto_stop)"
uploads_before="$(event_count upload_queued)"
replay "$TWIST_A"
wait_event "twist_record_start" 1 15
sleep 2   # nothing injected: room tone only
replay "$TWIST_B"
wait_event "discard" 1 15
discard_ev="$(adb_e logcat -d -s WearVoiceEvents:I 2>/dev/null | grep '"event":"discard"' | tail -1)"
case "$discard_ev" in
    *'"reason":"no_speech"'*) : ;;
    *) echo "e2e: FAIL - the no-speech take did not discard as no_speech ($discard_ev)" >&2; exit 1 ;;
esac
now_stops="$(event_count auto_stop)"
now_uploads="$(event_count upload_queued)"
if [ "$now_stops" -ne "$auto_stops_before" ] || [ "$now_uploads" -ne "$uploads_before" ]; then
    echo "e2e: FAIL - the no-speech take produced an auto_stop/upload (stops $auto_stops_before->$now_stops, uploads $uploads_before->$now_uploads)" >&2
    exit 1
fi
haptics="$(haptic_logs 3 | tr '\n' ' ')"
case "$haptics" in
    *recordingStopped*) echo "e2e: FAIL - a no-speech discard played an end haptic ($haptics)" >&2; exit 1 ;;
esac
echo "e2e: noise take discarded: $discard_ev"

echo "e2e: [6] legacy magnitude-only raise trace must not fire the twist detector"
twists_before="$(event_count twist_detected)"
replay "$LEGACY_RAISE"
sleep 6
twists_after="$(event_count twist_detected)"
if [ "$twists_after" -ne "$twists_before" ]; then
    echo "e2e: FAIL - a raise-shaped legacy trace produced a twist ($twists_before -> $twists_after)" >&2
    exit 1
fi
echo "e2e: legacy raise trace inert in twist mode"

echo "twist-toggle OK: twist starts and stops a take, pause held, noise discarded, raise trace inert"
