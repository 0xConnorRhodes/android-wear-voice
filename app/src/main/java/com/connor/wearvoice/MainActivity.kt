package com.connor.wearvoice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.io.File

/** Longest single recording; at the cap the clip auto-stops and sends. */
const val MAX_RECORD_MS = 600_000

/** Hold time on the recording screen that opens Settings (v8). */
const val HOLD_MS = 3000L

/** How fast the hold fill pulls back when the press ends early. */
const val RETRACT_MS = 180L

/** Lighter tint of the recording red (#8E1F1F) for the hold fill. */
private val HoldFillColor = Color(0xFFC65A5A)

internal sealed interface UiState {
    data object NeedPermission : UiState
    data object Denied : UiState
    data class Recording(val elapsedMs: Long) : UiState
    data class Error(val message: String) : UiState
    data object SettingsHome : UiState
    data class CueEditor(val cue: CueKind) : UiState
    data object ServerEditor : UiState
    data object Diagnostics : UiState
}

/**
 * The state the very first frame renders. When the mic permission is
 * already granted the first frame must be the recording screen: the
 * permission check is a synchronous package-manager lookup, so there
 * is no reason to paint "Mic permission" while an effect decides.
 * Seeding NeedPermission and correcting it from a LaunchedEffect put
 * the gray permission screen on every launch for as long as the first
 * effect took to run (about half a second on the watch).
 */
internal fun initialUiState(permissionGranted: Boolean): UiState =
    if (permissionGranted) UiState.Recording(0) else UiState.NeedPermission

/**
 * One job: record a voice command and hand it to the upload queue.
 * Launching (complication tap or launcher) starts recording as soon as
 * the mic permission is in hand; tapping the screen stops, queues the
 * upload, and immediately closes so the watch face comes back. The
 * queue runs on with no UI: WorkManager owns the clip from the moment
 * it is enqueued, and finishing the activity's lone task reveals the
 * watch face underneath.
 */
// Open so AssistActivity (the ACTION_ASSIST entry point) can reuse
// this exact recording flow by subclassing; see AssistantServices.kt.
open class MainActivity : ComponentActivity() {

    companion object {
        /** True while this activity's recorder is actually running. */
        @Volatile
        var recordingNow = false
            private set

        /**
         * Stop-and-send hook for an activity-owned recording, invoked
         * when the twist toggle fires while this activity owns the
         * take. It runs the same path as the 10 minute cap: end cue,
         * queue, exit. Null while no activity is around to own a
         * recording (the service teardown then covers it).
         */
        @Volatile
        var stopFromTrigger: (() -> Unit)? = null
            private set

        /** Test-only: this flag is process-global state and a failed
         * test must not leak it into the next test's sandbox. */
        internal fun testingResetRecordingFlag() {
            recordingNow = false
        }
    }

    private var recorder: MediaRecorder? = null
    private var currentClipId: String? = null
    private var currentFile: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The watch screen must not sleep mid-recording.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // A long-press start seconds after a raise that never armed
        // tags that raise's trace window as a missed trigger. Runs
        // before anything else touches the recorder so the marker
        // cannot interfere with the recording this launch is about to
        // start.
        Diagnostics.maybeTagMissed(this, source = "activity_launch")
        // While-in-use moment: start or upgrade the raise service's
        // foreground type so the microphone becomes usable for the
        // next raise (boot starts carry sensors-only authority). The
        // flag is set here, not only in onResume: the service start
        // dispatched from this launch must already see it when its
        // onStartCommand runs.
        RaiseToTalkService.appActivityInForeground = true
        RaiseToTalkService.ensureRunning(this, reason = "activity")
        // A raise-recording UI that arrives after its take already
        // ended (background-activity launch latency) must never open
        // a second, silent recording the user is not looking at: that
        // orphan recorder is what kept the detector's recording gate
        // up for whole wear sessions. Finish; the take the user spoke
        // was recorded by the service, and the watch face comes back.
        if (intent.getBooleanExtra("raise_recording", false) &&
            !RaiseToTalkService.recordingActive
        ) {
            finish()
            return
        }
        setContent { WearVoiceScreen(activity = this) }
        stopFromTrigger = {
            // Twist stop for a manual take: the same behavior as the
            // 10 minute cap, plus the end cue the tap path plays.
            Haptics.recordingStopped(this)
            try {
                stopAndSend()
            } catch (_: Exception) {
            }
            finish()
        }
    }

    private val notificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /**
     * Opens Settings. The notification permission is requested here,
     * on a deliberate surface: prompting at first launch would drop a
     * system dialog over the very first recording screen, which is
     * exactly the surface this app refuses to clutter.
     */
    fun enterSettingsHook() {
        requestNotificationPermissionIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        RaiseToTalkService.appActivityInForeground = true
    }

    override fun onPause() {
        RaiseToTalkService.appActivityInForeground = false
        super.onPause()
    }

    override fun onDestroy() {
        recorder?.let {
            try {
                it.stop()
            } catch (_: Exception) {
            }
            it.release()
        }
        recorder = null
        // The system can destroy the activity mid-recording (task
        // removed, launcher swipe-away). The recorder dies here, so
        // the detector's recording input dies with it, and the clip
        // half-written by this recorder is never enqueued: delete it
        // with its stamp instead of leaving it in the pending dir.
        recordingNow = false
        currentFile?.delete()
        currentClipId?.let { ClipStore.recordedAtFile(this, it).delete() }
        currentClipId = null
        currentFile = null
        stopFromTrigger = null
        super.onDestroy()
    }

    /** Starts the recorder; true when it is actually running. */
    fun startRecording(onError: (String) -> Unit): Boolean {
        // A raise-originated recording still running when a manual
        // entry lands is stopped like a tap (its clip already queued);
        // this blocks until the mic is free so the new recorder owns
        // it cleanly.
        RaiseToTalkService.requestStopFromActivity(this)
        val clipId = ClipStore.newClipId()
        val file = ClipStore.fileFor(this, clipId)
        // The clip's record-time stamp: captured once, at the moment
        // recording starts, persisted with the clip, and sent on every
        // upload attempt so the server can deliver in record order.
        var recordedAtMs = 0L
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        try {
            rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            // OGG/Opus: the transcription service does not accept the AMR formats.
            rec.setOutputFormat(MediaRecorder.OutputFormat.OGG)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            rec.setAudioEncodingBitRate(32_000)
            rec.setAudioSamplingRate(16_000)
            rec.setMaxDuration(MAX_RECORD_MS)
            rec.setOutputFile(file.absolutePath)
            rec.prepare()
            recordedAtMs = System.currentTimeMillis()
            rec.start()
        } catch (e: Exception) {
            rec.release()
            file.delete()
            onError("Could not start recording")
            return false
        }
        recorder = rec
        currentClipId = clipId
        currentFile = file
        recordingNow = true
        ClipStore.stampRecordedAt(this, clipId, recordedAtMs)
        // Ready cue: the recorder is actually running, so dictation can
        // start without looking. This is the one place
        // recording starts, so every entry point gets the cue: the
        // complication/launcher launch (MainActivity) and the
        // ACTION_ASSIST launch (AssistActivity subclasses this
        // activity and reuses this exact flow).
        Haptics.recordingStarted(this)
        return true
    }

    /**
     * Stops the recorder and queues the clip for upload. The enqueue
     * completes before this returns, so the caller can finish the
     * activity right away and leave the upload to WorkManager.
     */
    fun stopAndSend() {
        val rec = recorder ?: run { recordingNow = false; return }
        recorder = null
        recordingNow = false
        val clipId = currentClipId
        val file = currentFile
        currentClipId = null
        currentFile = null
        try {
            rec.stop()
        } catch (e: Exception) {
            // Too short to be a valid clip; drop it.
            file?.delete()
            clipId?.let { ClipStore.recordedAtFile(this, it).delete() }
            rec.release()
            throw e
        }
        rec.release()
        if (clipId != null && file != null && file.length() > 0) {
            UploadWorker.enqueue(this, clipId)
        }
    }

    /**
     * Stops the recorder and deletes the clip WITHOUT queueing an
     * upload. This is the discard path for entering Settings (v8): a
     * recording sacrificed to the settings hold must never be sent.
     */
    fun discardRecording() {
        val rec = recorder ?: run { recordingNow = false; return }
        recorder = null
        recordingNow = false
        val clipId = currentClipId
        val file = currentFile
        currentClipId = null
        currentFile = null
        try {
            rec.stop()
        } catch (_: Exception) {
            // A clip too short to stop cleanly is deleted anyway.
        }
        rec.release()
        file?.delete()
        clipId?.let { ClipStore.recordedAtFile(this, it).delete() }
        Log.i(
            "WearVoiceHaptics",
            "recordingDiscarded: clip file deleted, upload not enqueued",
        )
    }

    fun setMaxDurationListener(listener: () -> Unit) {
        recorder?.setOnInfoListener { _, what, _ ->
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                listener()
            }
        }
    }
}

@Composable
private fun WearVoiceScreen(activity: MainActivity) {
    val context = LocalContext.current
    // Read the permission synchronously so the first frame is already
    // the right screen (see initialUiState). checkSelfPermission is a
    // local lookup, cheap enough to run during the first composition.
    val permissionGranted = remember {
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }
    var state by remember { mutableStateOf(initialUiState(permissionGranted)) }
    var started by remember { mutableStateOf(false) }
    // True once the recorder is actually running. The first frame can
    // already show Recording (permission pre-granted) a moment before
    // the recorder starts; this keeps a tap landing in that gap from
    // finishing the activity with nothing recorded.
    var recorderLive by remember { mutableStateOf(false) }
    // Attach mode: this activity was launched by the raise flow after
    // speech was confirmed, and the raise service owns the recorder.
    // The extra decides this once and for the activity's whole life:
    // an attach launch never starts its own recording, even if the
    // service take ends while this screen is still composing (that
    // race used to leave an invisible activity recorder running, with
    // the detector blocked as recording until force-stop). The
    // effects below finish the activity when the service take is
    // gone, so the UI just reflects the service recording.
    var raiseAttached by remember {
        mutableStateOf(activity.intent.getBooleanExtra("raise_recording", false))
    }
    // Saved haptic patterns and the configured server base URL,
    // mirrored here so the settings summaries refresh after an edit
    // or a reset.
    var serverBaseUrl by remember { mutableStateOf(ServerPrefs.savedBaseUrl(context)) }
    var startPattern by remember { mutableStateOf(HapticPrefs.load(context, CueKind.START)) }
    var endPattern by remember { mutableStateOf(HapticPrefs.load(context, CueKind.END)) }
    var triggerMode by remember { mutableStateOf(TriggerPrefs.mode(context)) }
    fun cycleTriggerMode(): TriggerPrefs.Mode = when (triggerMode) {
        TriggerPrefs.Mode.TWIST -> TriggerPrefs.Mode.RAISE
        TriggerPrefs.Mode.RAISE -> TriggerPrefs.Mode.OFF
        TriggerPrefs.Mode.OFF -> TriggerPrefs.Mode.TWIST
    }
    // Hold-to-confirm fill state (Recording screen only).
    var pressOffset by remember { mutableStateOf(Offset.Zero) }
    var pressStartMs by remember { mutableStateOf(0L) }
    var isPressing by remember { mutableStateOf(false) }
    var holdProgress by remember { mutableStateOf(0f) }
    // True from the moment Settings opens until the finger that
    // completed the hold has been released; settings ignore input
    // while it is set so that same press cannot tap a settings row.
    var settingsAwaitRelease by remember { mutableStateOf(false) }
    val currentState by rememberUpdatedState(state)
    val currentRecorderLive by rememberUpdatedState(recorderLive)

    fun enterSettings() {
        // Triple cue first, then discard, then show Settings.
        Haptics.settingsEntered(context)
        if (raiseAttached) {
            // The recording this UI interrupted belongs to the raise
            // service: same v8 semantics, discard, never queue.
            RaiseToTalkService.requestDiscardFromActivity(context)
            raiseAttached = false
        } else {
            activity.discardRecording()
        }
        recorderLive = false
        holdProgress = 0f
        settingsAwaitRelease = true
        state = UiState.SettingsHome
        activity.enterSettingsHook()
    }

    fun finishRecording(fromTap: Boolean = false) {
        if (raiseAttached) {
            // Tap-to-stop for the attached raise recording: the
            // service plays its own end cue and queues the clip.
            if (fromTap) RaiseToTalkService.requestStopFromActivity(context)
            raiseAttached = false
            recorderLive = false
            activity.finish()
            return
        }
        // Stopped cue (tap only): vibrate first, so the feedback says
        // the tap registered even if the clip then turns out too
        // short to send. The 10-minute cap reaches this through the
        // same function but is not a tap, so it does not fire it.
        if (fromTap) {
            Haptics.recordingStopped(context)
        }
        // Stop and send: hand the clip to the upload queue, then close
        // immediately so the watch face comes back while the upload
        // runs in the background. A clip too short to encode drops
        // silently; the queue owns whatever did enqueue.
        try {
            activity.stopAndSend()
        } catch (_: Exception) {
        }
        activity.finish()
    }

    fun beginRecording() {
        state = UiState.Recording(0)
        recorderLive = activity.startRecording { msg -> state = UiState.Error(msg) }
        activity.setMaxDurationListener {
            // Cap reached: send what we have.
            finishRecording()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            beginRecording()
        } else {
            state = UiState.Denied
        }
    }

    LaunchedEffect(Unit) {
        if (started) return@LaunchedEffect
        started = true
        if (raiseAttached) {
            if (!RaiseToTalkService.recordingActive) {
                // The service take ended between onCreate and this
                // first effect: nothing to attach to, nothing to
                // start. Finish; the watch face comes back.
                activity.finish()
            } else {
                recorderLive = true // gestures control the raise recording
            }
        } else if (permissionGranted) {
            beginRecording()
        } else {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Attach mode: when the service's recording ends on its own
    // (silence stop, cap), exit to the watch face like the v8 flow.
    LaunchedEffect(raiseAttached) {
        if (!raiseAttached) return@LaunchedEffect
        while (true) {
            if (!RaiseToTalkService.recordingActive) {
                activity.finish()
                return@LaunchedEffect
            }
            delay(200)
        }
    }

    // Elapsed timer while recording.
    LaunchedEffect(state) {
        if (state is UiState.Recording) {
            var elapsed = (state as UiState.Recording).elapsedMs
            while (true) {
                delay(200)
                elapsed += 200
                val current = state
                if (current !is UiState.Recording) break
                state = UiState.Recording(elapsed)
            }
        }
    }

    // Hold progress: while a press is down on the recording screen the
    // fill grows linearly with elapsed hold time; reaching HOLD_MS
    // enters Settings. A press released early retracts the fill over
    // RETRACT_MS and leaves the recording untouched.
    LaunchedEffect(isPressing) {
        if (isPressing) {
            val start = pressStartMs
            while (true) {
                val elapsed = System.currentTimeMillis() - start
                holdProgress = (elapsed.toFloat() / HOLD_MS).coerceIn(0f, 1f)
                if (elapsed >= HOLD_MS) {
                    enterSettings()
                    break
                }
                delay(16)
            }
        } else if (holdProgress > 0f && currentState is UiState.Recording) {
            val from = holdProgress
            val t0 = System.currentTimeMillis()
            while (true) {
                val k = (System.currentTimeMillis() - t0).toFloat() / RETRACT_MS
                if (k >= 1f) {
                    holdProgress = 0f
                    break
                }
                holdProgress = from * (1f - k)
                delay(16)
            }
        }
    }

    // Settings touch guard fallback: the settings root also clears the
    // guard when it observes the release; this timeout covers any path
    // where that event is missed, so Settings can never stay locked.
    LaunchedEffect(settingsAwaitRelease) {
        if (settingsAwaitRelease) {
            delay(2000)
            settingsAwaitRelease = false
        }
    }

    // Settings screens (v8). Reached only via enterSettings(), which
    // has already discarded the recording; Done finishes the activity,
    // so leaving Settings never starts a recording.
    if (
        state is UiState.SettingsHome || state is UiState.CueEditor ||
        state is UiState.ServerEditor || state is UiState.Diagnostics
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(settingsAwaitRelease) {
                    if (settingsAwaitRelease) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                if (event.changes.any { !it.pressed && it.previousPressed }) {
                                    settingsAwaitRelease = false
                                    break
                                }
                            }
                        }
                    }
                }
        ) {
            when (val s = state) {
                UiState.SettingsHome -> SettingsHomeScreen(
                    serverBaseUrl = serverBaseUrl,
                    startPattern = startPattern,
                    endPattern = endPattern,
                    triggerMode = triggerMode,
                    interactive = !settingsAwaitRelease,
                    onCycleTrigger = {
                        triggerMode = cycleTriggerMode()
                        TriggerPrefs.setMode(context, triggerMode)
                        when (triggerMode) {
                            TriggerPrefs.Mode.OFF -> context.startService(
                                Intent(context, RaiseToTalkService::class.java)
                                    .setAction(RaiseToTalkService.ACTION_STOP_SERVICE)
                            )
                            else -> RaiseToTalkService.ensureRunning(context, reason = "settings")
                        }
                    },
                    onOpenServer = { state = UiState.ServerEditor },
                    onOpenCue = { cue -> state = UiState.CueEditor(cue) },
                    onOpenDiagnostics = { state = UiState.Diagnostics },
                    onReset = {
                        HapticPrefs.reset(context)
                        startPattern = HapticPrefs.load(context, CueKind.START)
                        endPattern = HapticPrefs.load(context, CueKind.END)
                    },
                    onDone = { activity.finish() },
                )
                is UiState.CueEditor -> CueEditorScreen(
                    cue = s.cue,
                    initialPattern = if (s.cue == CueKind.START) startPattern else endPattern,
                    interactive = !settingsAwaitRelease,
                    onBack = {
                        startPattern = HapticPrefs.load(context, CueKind.START)
                        endPattern = HapticPrefs.load(context, CueKind.END)
                        state = UiState.SettingsHome
                    },
                )
                UiState.ServerEditor -> ServerEditorScreen(
                    initialBaseUrl = ServerPrefs.savedBaseUrl(context),
                    initialToken = null,
                    interactive = !settingsAwaitRelease,
                    onBack = {
                        serverBaseUrl = ServerPrefs.savedBaseUrl(context)
                        state = UiState.SettingsHome
                    },
                )
                UiState.Diagnostics -> DiagnosticsScreen(
                    interactive = !settingsAwaitRelease,
                    onBack = { state = UiState.SettingsHome },
                )
                else -> Unit
            }
        }
        return
    }

    val (headline, subline, background) = when (val s = state) {
        is UiState.Recording -> Triple(
            "Recording",
            "${s.elapsedMs / 1000}s. Tap to stop and send.",
            Color(0xFF8E1F1F)
        )
        UiState.NeedPermission -> Triple(
            "Mic permission",
            "Allow the microphone to record commands.",
            Color.DarkGray
        )
        UiState.Denied -> Triple(
            "Permission denied",
            "Grant the microphone permission in Settings.",
            Color.DarkGray
        )
        is UiState.Error -> Triple("Problem", s.message, Color.DarkGray)
        UiState.SettingsHome, is UiState.CueEditor, UiState.ServerEditor, UiState.Diagnostics ->
            Triple("", "", Color.DarkGray) // Unreachable: handled above.
    }

    // Recording-screen gestures (v8), replacing the plain clickable:
    // - A quick tap (released before the long-press timeout) fires
    //   onTap on release, exactly the v7 stop-and-send.
    // - A press still down at the long-press timeout is consumed by
    //   the (deliberately empty) onLongPress handler, so it can never
    //   also fire onTap when it is finally released: it has become a
    //   hold. onPress tracks the press from its real offset; the hold
    //   LaunchedEffect grows the fill and enters Settings at HOLD_MS.
    val recordingGestures = Modifier.pointerInput(Unit) {
        detectTapGestures(
            onPress = { offset ->
                if (currentState is UiState.Recording && currentRecorderLive) {
                    pressOffset = offset
                    pressStartMs = System.currentTimeMillis()
                    isPressing = true
                    try {
                        tryAwaitRelease()
                    } finally {
                        isPressing = false
                    }
                } else {
                    tryAwaitRelease()
                }
            },
            onTap = {
                if (currentState is UiState.Recording && currentRecorderLive) {
                    finishRecording(fromTap = true)
                }
            },
            onLongPress = {
                // Consumed on purpose; see above. The hold's own action
                // runs from the onPress state and the hold effect.
            },
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(background)
            .then(recordingGestures)
            .padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
        if (state is UiState.Recording && holdProgress > 0f) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val corners = listOf(
                    Offset.Zero,
                    Offset(size.width, 0f),
                    Offset(0f, size.height),
                    Offset(size.width, size.height),
                )
                val maxDistance = corners.maxOf { (pressOffset - it).getDistance() }
                drawCircle(
                    color = HoldFillColor,
                    radius = holdProgress * maxDistance,
                    center = pressOffset,
                )
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = headline,
                style = MaterialTheme.typography.titleLarge,
                color = Color.White,
                textAlign = TextAlign.Center
            )
            if (subline.isNotEmpty()) {
                Text(
                    text = subline,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}
