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
import androidx.work.WorkManager
import kotlinx.coroutines.delay
import java.io.File

/** Longest single recording; at the cap the clip auto-stops and sends. */
const val MAX_RECORD_MS = 600_000

/**
 * How long the status screen stays open watching one clip's upload
 * before it closes and lets the upload continue in the background.
 * An upload proxied over the phone's Bluetooth link can take most of
 * a minute for a long clip; 90s covers realistic sends without
 * pinning the screen open indefinitely.
 */
const val SEND_PATIENCE_MS = 90_000L

/** Poll interval for the watched clip's WorkInfo while Sending. */
const val SEND_POLL_MS = 500L

private sealed interface UiState {
    data object NeedPermission : UiState
    data object Denied : UiState
    data class Recording(val elapsedMs: Long) : UiState
    data class Sending(val elapsedMs: Long) : UiState
    data object Queued : UiState
    data object QueuedBackground : UiState
    data object Sent : UiState
    data class Error(val message: String) : UiState
}

/**
 * One job: record a voice command and hand it to the upload queue.
 * Launching (complication tap or launcher) starts recording as soon as
 * the mic permission is in hand; tapping the screen stops and sends.
 */
class MainActivity : ComponentActivity() {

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

    fun startRecording(onError: (String) -> Unit) {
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
            return
        }
        recorder = rec
        currentClipId = clipId
        currentFile = file
    }

    /**
     * Stops the recorder and queues the clip for upload. Returns the
     * clip id when a clip was queued (the status screen watches that
     * clip's work), null when there was nothing to send.
     */
    fun stopAndSend(): String? {
        val rec = recorder ?: return null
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
        return if (clipId != null && file != null && file.length() > 0) {
            UploadWorker.enqueue(this, clipId)
            clipId
        } else {
            null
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
    var state by remember { mutableStateOf<UiState>(UiState.NeedPermission) }
    var started by remember { mutableStateOf(false) }
    // The clip queued by the most recent stop, and a counter bumped on
    // every stop so the watch effect below runs once per send.
    var pendingClipId by remember { mutableStateOf<String?>(null) }
    var sendWatch by remember { mutableStateOf(0) }

    fun finishRecording() {
        // Stop and send: hand the clip to the upload queue and let the
        // watch effect report that clip's real outcome.
        try {
            val clipId = activity.stopAndSend()
            pendingClipId = clipId
            state = if (clipId == null) UiState.Sent else UiState.Sending(0)
            sendWatch++
        } catch (e: Exception) {
            state = UiState.Error("Recording failed")
        }
    }

    fun beginRecording() {
        state = UiState.Recording(0)
        activity.startRecording { msg -> state = UiState.Error(msg) }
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
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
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

    // After a send, watch THIS clip's upload work (its per-clip tag)
    // and report the outcome the work actually reaches. Sending stays
    // up while the work is in flight, however long the network path
    // takes; Sent, offline Queued, and Problem each show for ~2s
    // before the app closes. If the upload is still in flight at the
    // patience cap, the screen says it continues in the background
    // and closes; the background retry carries on either way.
    LaunchedEffect(sendWatch) {
        if (sendWatch == 0) return@LaunchedEffect
        val clipId = pendingClipId
        if (clipId == null) {
            // Nothing was queued (empty clip): nothing to wait for.
            delay(2000)
            activity.finish()
            return@LaunchedEffect
        }
        val wm = WorkManager.getInstance(context)
        val tag = "${UploadWorker.TAG}-$clipId"
        var elapsedMs = 0L
        var outcome = SendOutcome.IN_FLIGHT
        while (elapsedMs < SEND_PATIENCE_MS) {
            val info = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    wm.getWorkInfosByTag(tag).get()
                }.firstOrNull()
            } catch (e: Exception) {
                null
            }
            outcome = sendOutcomeFor(info?.state)
            if (outcome != SendOutcome.IN_FLIGHT) break
            delay(SEND_POLL_MS)
            elapsedMs += SEND_POLL_MS
            if (state is UiState.Sending) {
                state = UiState.Sending(elapsedMs)
            }
        }
        state = when (outcome) {
            SendOutcome.SENT -> UiState.Sent
            SendOutcome.QUEUED_OFFLINE -> UiState.Queued
            SendOutcome.REJECTED -> UiState.Error("Upload was rejected.")
            SendOutcome.IN_FLIGHT -> UiState.QueuedBackground
        }
        delay(2000)
        activity.finish()
    }

    val (headline, subline, background) = when (val s = state) {
        is UiState.Recording -> Triple(
            "Recording",
            "${s.elapsedMs / 1000}s. Tap to stop and send.",
            Color(0xFF8E1F1F)
        )
        is UiState.Sending -> Triple(
            "Sending",
            "${s.elapsedMs / 1000}s",
            Color.DarkGray
        )
        UiState.Queued -> Triple(
            "Queued",
            "It will send when a network is available.",
            Color.DarkGray
        )
        UiState.QueuedBackground -> Triple(
            "Queued",
            "Upload continues in the background.",
            Color.DarkGray
        )
        UiState.Sent -> Triple("Sent", "", Color(0xFF1F6E2E))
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
            .clickable(enabled = state is UiState.Recording) {
                finishRecording()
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
