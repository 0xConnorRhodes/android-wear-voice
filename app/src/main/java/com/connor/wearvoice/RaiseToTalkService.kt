package com.connor.wearvoice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import java.io.File

/**
 * The raise-to-talk foreground service. One persistent job: watch the
 * wrist orientation through the RaiseDetector, and when a raise
 * passes the gates, open the microphone immediately (so the first
 * words land in the pre-speech buffer), run the voice gate over a
 * short listening window, and either continue into a normal clip
 * (existing haptic cue, existing silence-stop and tap-to-stop, existing
 * queue) or discard silently.
 *
 * Lifecycle: started at boot by BootReceiver and kept running with
 * START_STICKY, so a raise works without any app being open. Mic
 * authority follows the platform's while-in-use rules, and the
 * service makes those rules visible instead of hiding them:
 * - Started from the boot receiver (background start) it runs with
 *   the specialUse type only. Sensors work; the microphone cannot be
 *   authorized from this state on Android 14 rules.
 * - Any app activity launch (complication tap, assist long press,
 *   Settings) is a while-in-use moment: it restarts the service and
 *   the service then claims the microphone FGS type too. Mic access
 *   persists for as long as the service keeps running, including
 *   across the screen going dark.
 * - After a system kill and START_STICKY restart from the background,
 *   mic authority is gone until the next while-in-use moment. Raises
 *   in that state are refused with the mic_unavailable gate, logged,
 *   and counted, which is exactly the evidence the stock-reliability
 *   verdict needs.
 *
 * The screen is never touched on arm: the listening state shows up
 * only as an update to this service's own foreground notification,
 * which the service is allowed to post. The recording UI is attempted
 * only after speech is confirmed, and Wear OS background activity
 * launch rules may refuse it; the refusal is logged and the eyes-free
 * path (auto stop on silence, notification stop action) is the stock
 * fallback.
 */
class RaiseToTalkService : Service() {

    companion object {
        const val TAG_EVENTS = "WearVoiceEvents"
        const val ACTION_START = "com.connor.wearvoice.action.RAISE_START"
        const val ACTION_STOP_RECORDING = "com.connor.wearvoice.action.RAISE_STOP_RECORDING"
        const val ACTION_STOP_SERVICE = "com.connor.wearvoice.action.RAISE_STOP_SERVICE"
        const val ACTION_REPLAY_TRACE = "com.connor.wearvoice.debug.REPLAY_TRACE"
        const val ACTION_INJECT_AUDIO = "com.connor.wearvoice.debug.INJECT_AUDIO"

        /** Start reason extra: "boot", "activity", "debug". */
        const val EXTRA_REASON = "reason"

        const val NOTIF_ID = 41
        const val CHANNEL_ID = "raise_to_talk"

        /** True while a raise-originated recording is running. */
        @Volatile
        var recordingActive = false
            private set

        /** Set true from activity onResume, false onPause. While-in-use signal. */
        @Volatile
        var appActivityInForeground = false

        /** True once the running foreground service holds the mic type. */
        @Volatile
        var micAuthorized = false
            private set

        /** Starts (or while-in-use upgrades) the service if raise-to-talk is on. */
        fun ensureRunning(context: Context, reason: String) {
            if (!RaisePrefs.enabled(context)) return
            if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return
            val intent = Intent(context, RaiseToTalkService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_REASON, reason)
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        /**
         * Stops an in-flight raise recording as if the user tapped.
         * Blocks until the microphone is released so the caller can
         * start its own recording right after. True when something
         * was stopped.
         */
        fun requestStopFromActivity(context: Context): Boolean {
            if (!recordingActive) return false
            instance?.requestStop(block = true)
            return true
        }

        /**
         * Stops the raise recording with the settings-hold semantics:
         * deleted, never queued, no end cue. Used when the raise UI is
         * attached to the recording and the user completes the
         * hold-to-confirm.
         */
        fun requestDiscardFromActivity(context: Context): Boolean {
            if (!recordingActive) return false
            instance?.requestDiscard(block = true)
            return true
        }

        @Volatile
        private var instance: RaiseToTalkService? = null

        /**
         * Rebuilds the running detector from the current TuningPrefs
         * without a service restart. Called from TuningPrefs.set, so
         * both the ADB tuning broadcast and any future write path
         * apply live. State resets with the new detector: the first
         * raise after a reload needs a lowered period again, same as
         * after a service start, and that raise logs as
         * raise_without_down instead of vanishing.
         */
        fun reloadRunningDetector() {
            instance?.reloadDetector()
        }
    }

    private lateinit var sensorManager: SensorManager
    private lateinit var powerManager: PowerManager
    private lateinit var notificationManager: NotificationManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var detector: RaiseDetector? = null
    private var session: AudioSession? = null

    // Last-seen auxiliary sensor values for sample building.
    private var gyroMag = 0f
    private var offBody = false // false == on body (sensor fires 1 = on body)

    // Debug replay pacing state (debug builds only fire this action).
    private var replayControlsGateInputs = false

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_GYROSCOPE -> gyroMag = magnitude(event.values)
                Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT -> {
                    if (event.values.isNotEmpty()) offBody = event.values[0] <= 0.5f
                }
                Sensor.TYPE_GRAVITY -> onGravitySample(event)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private fun magnitude(v: FloatArray): Float {
        val x = v.getOrElse(0) { 0f }
        val y = v.getOrElse(1) { 0f }
        val z = v.getOrElse(2) { 0f }
        return kotlin.math.sqrt(x * x + y * y + z * z)
    }

    /**
     * The one detector input path. Real SensorManager events and the
     * debug trace replay both funnel through here, so a replayed
     * captured trace exercises exactly what live data exercises.
     */
    private fun onGravitySample(event: SensorEvent) {
        val gx = event.values.getOrElse(0) { 0f }
        val gy = event.values.getOrElse(1) { 0f }
        val gz = event.values.getOrElse(2) { 0f }
        val norm = magnitude(event.values)
        if (norm < 1f) return // degenerate readings
        val gzNorm = gz / norm

        val screen = if (replayControlsGateInputs) {
            // Live sensor events are suppressed during a replay: the
            // trace rows are the only input the detector should see.
            return
        } else {
            powerManager.isInteractive
        }
        val onBodyNow = if (replayControlsGateInputs) replayOnBody else !offBody

        val row = Diagnostics.TraceRow(
            tMs = System.currentTimeMillis(),
            gzNorm = gzNorm,
            gyroMag = gyroMag,
            onBody = onBodyNow,
            screenInteractive = screen,
        )
        Diagnostics.traceAppend(row)

        val det = detector ?: return
        val decision = det.onSample(
            DetectorSample(
                tMs = row.tMs,
                gzNorm = gzNorm,
                gyroMag = gyroMag,
                onBody = onBodyNow,
                screenInteractive = screen,
                dndBlocked = dndActive(),
                micAvailable = micAuthorized,
                recording = recordingActive || MainActivity.recordingNow,
            )
        )
        handleDecision(decision, row)
    }

    // Gate inputs supplied by the trace replay (debug only).
    @Volatile
    private var replayScreenState = false

    @Volatile
    private var replayOnBody = true

    private fun dndActive(): Boolean {
        val filter = notificationManager.currentInterruptionFilter
        return filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
            filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    }

    /** Last decision phase, for the phase-transition event stream. */
    private var lastDecisionPhase: DetectorDecision.Phase? = null

    private fun handleDecision(decision: DetectorDecision, row: Diagnostics.TraceRow) {
        val source = "raise"
        // Phase transitions into the two states that decide
        // eligibility (DOWN re-arms, RAISED consumes) are the states a
        // stuck detector shows; RAISING flips per sample and would
        // spam, so only these two log. The v19 export showed lowered
        // events with no re-arm and no way to see why: these fields
        // make the next export answer it directly.
        if (decision.phase != lastDecisionPhase) {
            val from = lastDecisionPhase
            lastDecisionPhase = decision.phase
            if (decision.phase == DetectorDecision.Phase.DOWN ||
                decision.phase == DetectorDecision.Phase.RAISED
            ) {
                Diagnostics.event(
                    this, "phase",
                    mapOf(
                        "to" to decision.phase.toString(),
                        "from" to (from?.toString() ?: "null"),
                        "gz" to row.gzNorm,
                        "saw_down" to decision.sawDown,
                    ),
                )
            }
        }
        if (decision.arm) {
            Diagnostics.onArm(this, source)
            Diagnostics.event(
                this, "arm",
                mapOf(
                    "source" to source,
                    "screen_interactive" to row.screenInteractive,
                    "on_body" to row.onBody,
                    "gz" to row.gzNorm,
                    "gyro" to row.gyroMag,
                    "phase" to decision.phase.toString(),
                ),
            )
            Diagnostics.persistWindow(
                this, "triggered", "arm",
                mapOf("gz" to row.gzNorm, "gyro" to row.gyroMag, "screen_interactive" to row.screenInteractive),
            )
            startSession()
        } else if (decision.blocked) {
            Diagnostics.onBlocked(this, decision.gateReason)
            Diagnostics.lastUnarmedRaiseMs = System.currentTimeMillis()
            Diagnostics.lastUnarmedRaiseReason = decision.gateReason
            Diagnostics.event(
                this, "blocked",
                mapOf(
                    "gate" to decision.gateReason,
                    "screen_interactive" to row.screenInteractive,
                    "on_body" to row.onBody,
                    "gz" to row.gzNorm,
                    "mic_authorized" to micAuthorized,
                    "phase" to decision.phase.toString(),
                    "saw_down" to decision.sawDown,
                    "recording_flag" to (recordingActive || MainActivity.recordingNow),
                ),
            )
            Diagnostics.persistWindow(this, "blocked", "blocked:${decision.gateReason}", emptyMap())
            if (decision.gateReason == "recording") {
                // A raise completed while a recording runs: the wrist
                // came back up mid-take, restoring the long budget.
                session?.onWristRaised()
            }
        } else if (decision.raiseWithoutDown) {
            // A raise completed but this detector never saw the wrist
            // lowered: service start or a tuning reload with the arm
            // already up. Not an arm, not a block; its own event so
            // the export shows it instead of a silent gap.
            Diagnostics.onRaiseWithoutDown(this)
            Diagnostics.event(
                this, "raise_without_down",
                mapOf(
                    "gz" to row.gzNorm,
                    "gyro" to row.gyroMag,
                    "phase" to decision.phase.toString(),
                    "saw_down" to decision.sawDown,
                    "recording_flag" to (recordingActive || MainActivity.recordingNow),
                ),
            )
            Diagnostics.persistWindow(
                this, "raise_without_down", "raise_without_down",
                mapOf("gz" to row.gzNorm),
            )
        } else if (decision.lowered) {
            Diagnostics.event(
                this, "lowered",
                mapOf(
                    "gz" to row.gzNorm,
                    "phase" to decision.phase.toString(),
                    "saw_down" to decision.sawDown,
                ),
            )
            // A take in flight ends on the short budget once the
            // wrist drops, so lowering the arm finishes the dictation.
            session?.onWristLowered()
        }
    }

    // ---- lifecycle -------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        instance = this
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID, "Raise to talk", NotificationManager.IMPORTANCE_LOW
            ).apply { setShowBadge(false) }
        )
        Diagnostics.onServiceStart(this)
        Diagnostics.event(this, "service_start", mapOf("mic_authorized" to micAuthorized))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The mic type is only legal to claim in a while-in-use moment;
        // boot starts and sticky restarts run sensors-only until an
        // activity launch upgrades the service.
        val whileInUse = appActivityInForeground
        startForegroundEx(whileInUse)

        when (intent?.action) {
            ACTION_STOP_RECORDING -> {
                session?.requestStop(block = false)
                return START_STICKY
            }
            ACTION_STOP_SERVICE -> {
                session?.requestStop(block = true)
                stopSensors()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REPLAY_TRACE -> return handleReplay(intent)
            ACTION_INJECT_AUDIO -> return handleInject(intent)
        }

        startSensors()
        return START_STICKY
    }

    private fun startForegroundEx(whileInUse: Boolean) {
        // A background re-start of an ALREADY-running service (the
        // debug hooks do this) must not strip the microphone claim
        // earned at the last while-in-use moment: the claim stands
        // for as long as the service keeps running.
        val keepMic = micAuthorized && !whileInUse
        val types = if (whileInUse || keepMic) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        val before = micAuthorized
        try {
            // The service's foreground notification mirrors the
            // session state (idle / listening / recording); a re-start
            // must not reset it to idle mid-recording.
            startForeground(NOTIF_ID, currentNotification(), types)
            micAuthorized = whileInUse || keepMic
        } catch (e: Exception) {
            // A refused mic claim must not kill the service: fall back
            // to the sensors-only foreground state.
            Log.w(TAG_EVENTS, "startForeground mic claim refused: $e")
            micAuthorized = false
            startForeground(NOTIF_ID, currentNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        }
        if (micAuthorized != before) {
            Diagnostics.event(
                this, "mic_authority",
                mapOf("granted" to micAuthorized, "while_in_use" to whileInUse),
            )
        }
    }

    override fun onDestroy() {
        session?.requestStop(block = true)
        stopSensors()
        instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startSensors() {
        // A new detector starts from UNKNOWN; the phase-transition log
        // must not compare against the old detector's last phase.
        lastDecisionPhase = null
        detector = RaiseDetector(TuningPrefs.load(this))
        val gravity = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
        if (gravity == null) {
            // Gravity is a fused virtual sensor; every Wear device
            // ships it, but the accelerometer is a usable fallback via
            // the same math (the low-pass is the fusion's job).
            Diagnostics.event(this, "sensor_fallback_accelerometer", emptyMap())
            sensorManager.registerListener(
                sensorListener,
                sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER),
                SensorManager.SENSOR_DELAY_UI,
            )
        } else {
            sensorManager.registerListener(sensorListener, gravity, SensorManager.SENSOR_DELAY_UI)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensorManager.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_UI)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT)?.let {
            sensorManager.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    private fun stopSensors() {
        sensorManager.unregisterListener(sensorListener)
    }

    private fun reloadDetector() {
        // Only the hot-reload path logs: a service start constructs
        // its detector without a reload event.
        lastDecisionPhase = null
        detector = RaiseDetector(TuningPrefs.load(this))
        Diagnostics.event(this, "tuning_reloaded", emptyMap())
    }

    // ---- notifications ---------------------------------------------

    private fun idleNotification(): Notification =
        baseNotification("Raise to talk on", "Raise your wrist and talk.")

    private fun listeningNotification(): Notification =
        baseNotification("Listening", "Say your command.")

    private fun recordingNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this, 2,
            Intent(this, RaiseToTalkService::class.java).setAction(ACTION_STOP_RECORDING),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_snowflake)
            .setContentTitle("Recording")
            .setContentText("Speaking. Stop from the notification.")
            .setOngoing(true)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun baseNotification(title: String, text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_snowflake)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .build()

    private fun showNotification(n: Notification) {
        lastNotification = n
        notificationManager.notify(NOTIF_ID, n)
    }

    /** The latest state notification, for startForeground re-claims. */
    private var lastNotification: Notification? = null

    private fun currentNotification(): Notification =
        lastNotification ?: idleNotification()

    // ---- the audio session ------------------------------------------

    private fun startSession() {
        if (session?.running == true) return
        val s = AudioSession()
        session = s
        Thread(s, "raise-audio").start()
    }

    private fun requestStop(block: Boolean) {
        session?.requestStop(block)
    }

    private fun requestDiscard(block: Boolean) {
        session?.requestDiscard(block)
    }

    /**
     * Debug-only audio injection: pattern and duration are set by the
     * debug hooks receiver; the session read loop serves synthetic
     * chunks while a pattern is active.
     */
    object AudioInjector {
        const val PATTERN_SPEECH = "speech"
        const val PATTERN_SILENCE = "silence"

        @Volatile
        var pattern: String? = null

        @Volatile
        var untilMs: Long = 0L
    }

    private fun handleInject(intent: Intent): Int {
        val pattern = intent.getStringExtra("pattern") ?: AudioInjector.PATTERN_SPEECH
        val ms = intent.getLongExtra("ms", 1500L)
        AudioInjector.pattern = pattern
        AudioInjector.untilMs = System.currentTimeMillis() + ms
        Diagnostics.event(
            this, "debug_inject_audio",
            mapOf("pattern" to pattern, "ms" to ms),
        )
        return START_STICKY
    }

    /** Replays a JSONL trace through the real detector input path. */
    private fun handleReplay(intent: Intent): Int {
        // The trace may arrive as raw JSONL (persisted-window replay)
        // or base64 (the ADB hook: base64 survives both host and
        // device shell quoting, unlike multi-line JSON).
        val traceJson = intent.getStringExtra("trace_b64")
            ?.let { String(android.util.Base64.decode(it, android.util.Base64.DEFAULT)) }
            ?: intent.getStringExtra("trace")
            ?: return START_STICKY
        val speed = intent.getFloatExtra("speed", 8f).coerceIn(1f, 100f)
        try {
            // Each replay is a fresh detector session: trace time and
            // wall time must not mix across replays.
            lastDecisionPhase = null
            detector = RaiseDetector(TuningPrefs.load(this))
            // Both shapes arrive here: a JSON array (persisted-window
            // replay) and NDJSON (raw rows inline from the ADB hook).
            val arr: org.json.JSONArray = if (traceJson.trimStart().startsWith("[")) {
                org.json.JSONArray(traceJson)
            } else {
                org.json.JSONArray().also { a ->
                    for (line in traceJson.lines()) {
                        if (line.isNotBlank()) a.put(org.json.JSONObject(line))
                    }
                }
            }
            replayControlsGateInputs = true
            replayScreenState = false
            replayOnBody = true
            var prevT = -1L
            var delayAcc = 0L
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val t = o.getLong("t")
                val gz = o.getDouble("gz").toFloat()
                val gy = o.getDouble("gy").toFloat()
                val ob = o.optInt("ob", 1) == 1
                val sc = o.optInt("sc", 0) == 1
                val dt = if (prevT < 0) 0L else t - prevT
                prevT = t
                delayAcc += (dt / speed).toLong().coerceAtLeast(2L)
                mainHandler.postDelayed({
                    replayScreenState = sc
                    replayOnBody = ob
                    gyroMag = gy
                    // Synthesize the gravity event the detector path
                    // consumes, from the row's gz norm, and decide on
                    // the TRACE's clock: pacing compresses real time,
                    // so wall-clock deltas would never satisfy the
                    // detector's down/hold durations.
                    val g = gz * 9.81f
                    val ev = SensorEventFake(
                        floatArrayOf(0f, kotlin.math.sqrt((9.81f * 9.81f - g * g).coerceAtLeast(0f)), g)
                    )
                    onReplayedGravity(ev, traceT = t)
                }, delayAcc)
            }
            mainHandler.postDelayed({ replayControlsGateInputs = false }, delayAcc + 500)
            Diagnostics.event(this, "debug_replay_start", mapOf("rows" to arr.length(), "speed" to speed))
        } catch (e: Exception) {
            Diagnostics.event(this, "debug_replay_error", mapOf("error" to e.toString()))
            replayControlsGateInputs = false
        }
        return START_STICKY
    }

    private fun onReplayedGravity(ev: SensorEventFake, traceT: Long) {
        if (instance == null) return
        val gx = ev.values[0]
        val gy = ev.values[1]
        val gz = ev.values[2]
        val norm = kotlin.math.sqrt(gx * gx + gy * gy + gz * gz)
        if (norm < 1f) return
        val gzNorm = gz / norm
        val screen = replayScreenState
        val onBodyNow = replayOnBody
        val row = Diagnostics.TraceRow(
            tMs = System.currentTimeMillis(),
            gzNorm = gzNorm,
            gyroMag = gyroMag,
            onBody = onBodyNow,
            screenInteractive = screen,
        )
        Diagnostics.traceAppend(row)
        val det = detector ?: return
        val decision = det.onSample(
            DetectorSample(
                tMs = traceT,
                gzNorm = gzNorm,
                gyroMag = gyroMag,
                onBody = onBodyNow,
                screenInteractive = screen,
                dndBlocked = dndActive(),
                micAvailable = micAuthorized,
                recording = recordingActive || MainActivity.recordingNow,
            )
        )
        handleDecision(decision, row)
    }

    /** Minimal stand-in for SensorEvent (final class in the framework). */
    class SensorEventFake(val values: FloatArray)

    /** The audio session's internal phases. */
    private enum class SessionPhase { LISTENING, RECORDING }

    /**
     * One raise's audio lifecycle: open the mic, buffer pre-speech,
     * gate, then record to a WAV clip and hand it to the queue.
     */
    private inner class AudioSession : Runnable {
        @Volatile
        var running = true
            private set

        @Volatile
        private var stopRequested = false

        /** Stop like a tap (queue + end cue) when false; stop like the
         * settings hold (delete, no end cue) when true. */
        @Volatile
        private var discardRequested = false

        fun requestStop(block: Boolean) {
            stopRequested = true
            if (block) {
                joinSelf()
            }
        }

        fun requestDiscard(block: Boolean) {
            discardRequested = true
            requestStop(block)
        }

        /** The active take's silence policy, null outside recording. */
        @Volatile
        private var silencePolicy: SilenceStop? = null

        /** Wrist lowered mid-take (detector path): flips the budget. */
        fun onWristLowered() {
            silencePolicy?.setWristLowered(true)
        }

        /** A raise completed while recording, so the wrist is back up. */
        fun onWristRaised() {
            silencePolicy?.setWristLowered(false)
        }

        private fun joinSelf() {
            // Called from another (main) thread; wait for the loop to
            // finish so the mic is released before the caller starts
            // its own recording.
            val t = threadRef ?: return
            try {
                t.join(1500)
            } catch (_: InterruptedException) {
            }
        }

        @Volatile
        private var threadRef: Thread? = null

        override fun run() {
            threadRef = Thread.currentThread()
            try {
                runSession()
            } finally {
                running = false
                recordingActive = false
                val self = this
                mainHandler.post {
                    // A newer session may already own the field: an arm
                    // can race this teardown once recordingActive is
                    // false. Only the owner clears the pointer and
                    // repaints idle; clearing a newer session's field
                    // used to leave two takes running and let a stale
                    // idle notification cover a live recording.
                    if (session === self) {
                        session = null
                        showNotification(idleNotification())
                    }
                }
            }
        }

        private fun runSession() {
            val tuning = TuningPrefs.load(this@RaiseToTalkService)
            val minBuf = AudioRecord.getMinBufferSize(
                16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                micFailed("minbuf $minBuf")
                return
            }
            val rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 4,
                )
            } catch (e: Exception) {
                micFailed("open: $e")
                return
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                micFailed("state ${rec.state}")
                return
            }
            val chunkSamples = 320 // 20 ms at 16 kHz
            val buf = ShortArray(chunkSamples)
            val preBuf = ArrayDeque<ShortArray>()
            val preChunks = (tuning.prespeechBufferMs / 20).coerceAtLeast(1).toInt()
            val gate = ListeningGate(
                tuning.listeningWindowMs, tuning.speechRms,
                maxSpeechRms = tuning.speechCeilingRms,
                swingRatio = tuning.speechSwingRatio,
            )
            val silence = SilenceStop(
                tuning.silenceStopMs,
                tuning.dictationStopMs,
                tuning.dictationArmMs,
                maxSpeechRms = tuning.speechCeilingRms,
 )
            silencePolicy = silence

            try {
                rec.startRecording()
            } catch (e: Exception) {
                rec.release()
                micFailed("start: $e")
                return
            }
            recordingActive = true
            mainHandler.post { showNotification(listeningNotification()) }
            Diagnostics.event(
                this@RaiseToTalkService, "listening",
                mapOf("window_ms" to tuning.listeningWindowMs, "mic_authorized" to micAuthorized),
            )

            var phase = SessionPhase.LISTENING
            var listenStartMs = 0L
            var confirmMs = 0L
            var writer: WavClipWriter? = null
            var clipId: String? = null
            var clipFile: File? = null
            var recordedAt = 0L
            var recordedMs = 0L
            var dictationLogged = false
            var lastChunkAtMs = 0L
            val t0 = System.currentTimeMillis()

            // How long a recording may sit without a single chunk
            // after a stop was requested before the take is ended by
            // wall time (a mic that wedged mid-take). Healthy chunks
            // arrive every 20 ms; even a loaded system stays well
            // under a second between reads.
            val micStallMs = 1200L

            // Take-end paths, extracted so every stop trigger (chunk
            // silence, tap, settings hold, the 10 minute cap, a
            // stalled mic stream) runs exactly one implementation. A
            // finished take must always clear recordingActive, which
            // the session finally owns; these only decide the clip's
            // fate and the events.
            fun discardTake() {
                // Settings-hold semantics: the recording this UI
                // interrupted is deleted, never queued, no end cue.
                Diagnostics.event(
                    this@RaiseToTalkService, "discard",
                    mapOf("reason" to "settings_hold", "clip" to clipId, "ms" to recordedMs),
                )
                Diagnostics.persistWindow(
                    this@RaiseToTalkService, "discarded", "discard:settings_hold", emptyMap(),
                )
                writer?.abort()
                clipId?.let {
                    ClipStore.recordedAtFile(this@RaiseToTalkService, it).delete()
                }
            }

            fun endTake(reason: String) {
                writer?.finalizeClip()
                Diagnostics.event(
                    this@RaiseToTalkService, "auto_stop",
                    mapOf(
                        "reason" to reason,
                        "clip" to clipId,
                        "ms" to recordedMs,
                        "budget_ms" to silence.budgetMs(),
                        "speech_ms" to silence.totalSpeechMs,
                    ),
                )
                // Existing end cue.
                Haptics.recordingStopped(this@RaiseToTalkService)
                val id = clipId
                val f = clipFile
                if (id != null && f != null && f.isFile && f.length() > 44) {
                    UploadWorker.enqueue(this@RaiseToTalkService, id)
                    Diagnostics.event(
                        this@RaiseToTalkService, "upload_queued",
                        mapOf("clip" to id, "bytes" to f.length(), "stop" to reason),
                    )
                    Diagnostics.persistWindow(
                        this@RaiseToTalkService, "triggered", "upload:$reason",
                        mapOf(
                            // The listening-window energy shape that
                            // decided the confirm: flat series = noise
                            // floor, varying = speech.
                            "audio_rms" to org.json.JSONArray(gate.rmsSeries),
                        ),
                    )
                } else {
                    f?.delete()
                    id?.let { ClipStore.recordedAtFile(this@RaiseToTalkService, it).delete() }
                }
            }

            try {
                loop@ while (running) {
                    val nowGuard = System.currentTimeMillis()
                    if (listenStartMs == 0L) listenStartMs = nowGuard
                    // Failsafes on wall time, independent of chunk
                    // flow: a mic that delivers nothing (no audio hw,
                    // revoked access) still expires the window, and a
                    // recording whose stream stalls still honors the
                    // cap.
                    if (phase == SessionPhase.LISTENING &&
                        nowGuard - listenStartMs >= tuning.listeningWindowMs + 750
                    ) {
                        Diagnostics.onDiscarded(this@RaiseToTalkService, "raise")
                        Diagnostics.event(
                            this@RaiseToTalkService, "discard",
                            mapOf("reason" to "window_timeout_no_chunks"),
                        )
                        Diagnostics.persistWindow(
                            this@RaiseToTalkService, "discarded", "discard:window_timeout", emptyMap(),
                        )
                        break@loop
                    }
                    if (phase == SessionPhase.RECORDING) {
                        // Wall-time failsafes that hold even when the
                        // mic delivers no chunks at all. The old cap
                        // check only set a flag the chunk path
                        // honored, so a stream that stalled after the
                        // confirm never ended the take and kept the
                        // recording gate up until force-stop.
                        if (nowGuard - confirmMs >= MAX_RECORD_MS) {
                            stopRequested = true
                            if (discardRequested) discardTake() else endTake("max_duration")
                            break@loop
                        }
                        if (stopRequested &&
                            lastChunkAtMs > 0L &&
                            nowGuard - lastChunkAtMs >= micStallMs
                        ) {
                            // A stop (tap, settings hold, notification
                            // stop) whose audio stream died mid-take:
                            // end the take exactly as a live chunk
                            // would have.
                            if (discardRequested) discardTake() else endTake("tap")
                            break@loop
                        }
                    }
                    val n: Int
                    val injected = AudioInjector.pattern?.takeIf {
                        System.currentTimeMillis() < AudioInjector.untilMs
                    }
                    if (injected != null) {
                        // Debug injection: synthetic chunks through the
                        // same read-consume path as live audio.
                        injectChunk(buf, injected)
                        n = buf.size
                        Thread.sleep(18)
                    } else {
                        n = rec.read(buf, 0, chunkSamples)
                        if (n <= 0) {
                            // No audio yet (emulator with no audio hw,
                            // transient underrun): nap instead of spin.
                            Thread.sleep(10)
                            continue
                        }
                    }
                    if (n <= 0) continue
                    val now = System.currentTimeMillis()
                    val rms = rmsOf(buf, n)
                    when (phase) {
                        SessionPhase.LISTENING -> {
                            if (stopRequested) {
                                // Interrupted before speech: same as a
                                // quiet window, nothing to delete.
                                Diagnostics.persistWindow(
                                    this@RaiseToTalkService, "discarded", "discard:interrupted", emptyMap(),
                                )
                                break@loop
                            }
                            preBuf.addLast(buf.copyOf(n))
                            if (preBuf.size > preChunks) preBuf.removeFirst()
                            when (gate.onChunk(now, rms, 20)) {
                                ListeningGate.Verdict.CONFIRMED -> {
                                    phase = SessionPhase.RECORDING
                                    // The confirm chunk is real speech:
                                    // prime the silence tracker so the
                                    // trailing-silence budget measures
                                    // from this moment.
                                    silence.markSpeech(now)
                                    clipId = ClipStore.newClipId()
                                    clipFile = File(
                                        ClipStore.pendingDir(this@RaiseToTalkService),
                                        "$clipId.wav",
                                    )
                                    writer = WavClipWriter(clipFile)
                                    writer.open()
                                    for (c in preBuf) writer.append(c)
                                    recordedAt = System.currentTimeMillis()
                                    ClipStore.stampRecordedAt(
                                        this@RaiseToTalkService, clipId, recordedAt
                                    )
                                    Diagnostics.onConfirmed(this@RaiseToTalkService, "raise")
                                    confirmMs = System.currentTimeMillis()
                                    Diagnostics.event(
                                        this@RaiseToTalkService, "speech_confirmed",
                                        mapOf(
                                            "rms" to rms,
                                            "max_rms" to gate.observedMaxRms,
                                            "floor_rms" to gate.observedFloorRms,
                                            "clip" to clipId,
                                        ),
                                    )
                                    // Existing start cue, exactly as on
                                    // the activity path.
                                    Haptics.recordingStarted(this@RaiseToTalkService)
                                    mainHandler.post {
                                        showNotification(recordingNotification())
                                        tryLaunchRecordingUi()
                                    }
                                }
                                ListeningGate.Verdict.EXPIRED -> {
                                    Diagnostics.onDiscarded(this@RaiseToTalkService, "raise")
                                    Diagnostics.event(
                                        this@RaiseToTalkService, "discard",
                                        mapOf(
                                            "max_rms" to gate.observedMaxRms,
                                            "floor_rms" to gate.observedFloorRms,
                                            "reason" to "no_speech",
                                        ),
                                    )
                                    Diagnostics.persistWindow(
                                        this@RaiseToTalkService, "discarded", "discard:no_speech",
                                        mapOf(
                                            "max_rms" to gate.observedMaxRms,
                                            "floor_rms" to gate.observedFloorRms,
                                            "audio_rms" to org.json.JSONArray(gate.rmsSeries),
                                        ),
                                    )
                                    break@loop
                                }
                                ListeningGate.Verdict.LISTENING -> Unit
                            }
                        }
                        SessionPhase.RECORDING -> {
                            writer?.append(buf, n)
                            recordedMs += 20
                            lastChunkAtMs = now
                            val signal = silence.onChunk(now, rms, tuning.speechRms, chunkMs = 20)
                            if (signal == SilenceStop.Signal.WARN) {
                                // One short pulse ahead of an impending
                                // silence stop; speech resets the run and
                                // the warning can fire again next run.
                                Haptics.silenceWarning(this@RaiseToTalkService)
                                Diagnostics.event(
                                    this@RaiseToTalkService, "silence_warn",
                                    mapOf("budget_ms" to silence.budgetMs()),
                                )
                            }
                            if (silence.dictationArmed && !dictationLogged) {
                                dictationLogged = true
                                Diagnostics.event(
                                    this@RaiseToTalkService, "dictation_armed",
                                    mapOf(
                                        "speech_ms" to silence.totalSpeechMs,
                                        "budget_ms" to silence.budgetMs(),
                                    ),
                                )
                            }
                            val silenceHit = signal == SilenceStop.Signal.STOP
                            if (silenceHit || stopRequested) {
                                if (discardRequested) {
                                    discardTake()
                                } else {
                                    endTake(if (silenceHit) "silence" else "tap")
                                }
                                break@loop
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Diagnostics.event(this@RaiseToTalkService, "session_error", mapOf("error" to e.toString()))
                writer?.abort()
                clipId?.let { ClipStore.recordedAtFile(this@RaiseToTalkService, it).delete() }
            } finally {
                try {
                    rec.stop()
                } catch (_: Exception) {
                }
                rec.release()
                AudioInjector.pattern = null
            }
        }

        private fun injectChunk(buf: ShortArray, pattern: String) {
            if (pattern == AudioInjector.PATTERN_SILENCE) {
                buf.fill(0)
                return
            }
            // Speech pattern: noise bursts (300 ms on, 200 ms off) at
            // an RMS around 0.08, comfortably above the default
            // speech threshold.
            val t = System.currentTimeMillis()
            val loud = (t % 500) < 300
            for (i in buf.indices) {
                buf[i] = if (loud) {
                    ((Math.random() * 2 - 1) * 2000).toInt().toShort()
                } else {
                    ((Math.random() * 2 - 1) * 120).toInt().toShort()
                }
            }
        }

        private fun micFailed(detail: String) {
            Diagnostics.onBlocked(this@RaiseToTalkService, "mic_unavailable")
            Diagnostics.event(
                this@RaiseToTalkService, "mic_open_failed",
                mapOf("detail" to detail, "mic_authorized" to micAuthorized),
            )
            Diagnostics.persistWindow(this@RaiseToTalkService, "blocked", "mic_open_failed", emptyMap())
        }

    }

    /**
     * Post-confirm UI attempt. Background activity launch rules decide
     * the outcome; a refusal is logged and the eyes-free path carries
     * the recording (silence auto-stop, notification stop action).
     */
    private fun tryLaunchRecordingUi() {
        try {
            val i = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra("raise_recording", true)
            startActivity(i)
            Diagnostics.event(this, "ui_launch_attempted", mapOf("outcome" to "dispatched"))
        } catch (e: Exception) {
            Diagnostics.event(this, "ui_launch_blocked", mapOf("error" to e.toString()))
        }
    }
}
