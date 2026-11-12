package com.connor.wearvoice

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.io.File

/** Longest single recording; at the cap the clip auto-stops and sends. */
const val MAX_RECORD_MS = 600_000

internal sealed interface UiState {
    data object NeedPermission : UiState
    data object Denied : UiState
    data class Recording(val elapsedMs: Long) : UiState
    data class Error(val message: String) : UiState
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

    private var recorder: MediaRecorder? = null
    private var currentClipId: String? = null
    private var currentFile: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The watch screen must not sleep mid-recording.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { WearVoiceScreen(activity = this) }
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
        super.onDestroy()
    }

    /** Starts the recorder; true when it is actually running. */
    fun startRecording(onError: (String) -> Unit): Boolean {
        val clipId = ClipStore.newClipId()
        val file = ClipStore.fileFor(this, clipId)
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
        val rec = recorder ?: return
        recorder = null
        val clipId = currentClipId
        val file = currentFile
        currentClipId = null
        currentFile = null
        try {
            rec.stop()
        } catch (e: Exception) {
            // Too short to be a valid clip; drop it.
            file?.delete()
            rec.release()
            throw e
        }
        rec.release()
        if (clipId != null && file != null && file.length() > 0) {
            UploadWorker.enqueue(this, clipId)
        }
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

    fun finishRecording(fromTap: Boolean = false) {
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
        if (permissionGranted) {
            beginRecording()
        } else {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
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
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(background)
            .clickable(enabled = state is UiState.Recording && recorderLive) {
                finishRecording(fromTap = true)
            }
            .padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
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
