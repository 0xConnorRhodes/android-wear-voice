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
# only after the configured server answers 2xx - so a vanished .ogg
# under files/pending after the app is gone means the queue ran to the
# server with no UI. The server here is a local HTTP stub on the host
# (the emulator reaches it at 10.0.2.2) that this scenario starts and
# points the app at through its Server settings (shared_prefs written
# via run-as before launch); no external server is involved. Recording
# is only ~4s: no status screen exists anymore, so nothing needs a
# stretched in-flight window.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

PKG="com.connor.wearvoice"
PORT="${E2E_UPLOAD_PORT:-8611}"
SRV_XML="$(mktemp /tmp/e2e-wearvoice-server.XXXXXX.xml)"
SERVER_PID=""

cleanup() {
    if [ -n "$SERVER_PID" ]; then
        kill "$SERVER_PID" 2>/dev/null || true
        wait "$SERVER_PID" 2>/dev/null || true
    fi
    rm -f "$SRV_XML"
}
trap cleanup EXIT

# The upload stub: answers 200 to every POST, no parsing.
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
echo "e2e: upload stub on host port $PORT (device sees http://10.0.2.2:$PORT)"

# Mic permission up front so the launch goes straight to Recording.
adb_e shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am force-stop "$PKG" >/dev/null 2>&1 || true

# Point the app's Server settings at the stub before first launch.
adb_e shell run-as "$PKG" mkdir -p shared_prefs files/pending >/dev/null 2>&1 || true
printf '<?xml version='"'"'1.0'"'"' encoding='"'"'utf-8'"'"' standalone='"'"'yes'"'"' ?><map><string name="base_url">http://10.0.2.2:%s</string><string name="token">e2e-token</string></map>' "$PORT" > "$SRV_XML"
adb_e push "$SRV_XML" /data/local/tmp/e2e-server.xml >/dev/null
adb_e shell run-as "$PKG" cp /data/local/tmp/e2e-server.xml shared_prefs/server.xml
adb_e shell rm -f /data/local/tmp/e2e-server.xml
adb_e shell run-as "$PKG" cat shared_prefs/server.xml | grep -q "10.0.2.2:$PORT" || {
    echo "e2e: FAIL - server prefs not written" >&2
    exit 1
}
echo "e2e: server prefs point at the host stub"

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
# proves the enqueued work ran to the stub in the background.
# The queue drains in the background with no UI. On an emulator the
# system may reap the empty app process and hand the work to
# JobScheduler, which batches it, so allow a generous window.
cleared=0
for i in $(seq 1 240); do
    remaining="$(adb_e shell run-as "$PKG" ls files/pending 2>/dev/null | grep -c 'ogg' || true)"
    if [ "$remaining" = "0" ]; then
        cleared=1
        break
    fi
    # Emulator job batching parks the queued upload for minutes
    # (WorkManager's SystemJobService registers as JobScheduler ids
    # 0..2 for this app); force-run them as a test hook so the
    # scenario stays deterministic.
    if [ $((i % 10)) -eq 0 ]; then
        for jid in 0 1 2; do
            adb_e shell cmd jobscheduler run -f "$PKG" "$jid" >/dev/null 2>&1 || true
        done
    fi
    sleep 1
done
if [ "$cleared" -ne 1 ]; then
    echo "e2e: FAIL - pending clip still on the watch 240s after exit (ogg count=$remaining)" >&2
    exit 1
fi

# Leave the device on defaults for any later scenario.
adb_e shell run-as "$PKG" rm -f shared_prefs/server.xml >/dev/null 2>&1 || true

echo "auto-return OK: tap -> app exited to launcher in ~$((app_gone_at * 2))00ms -> clip uploaded to the local stub in background and cleared"
