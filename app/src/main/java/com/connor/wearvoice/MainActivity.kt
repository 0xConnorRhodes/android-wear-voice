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
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.delay
import java.io.File

/** Longest single recording; at the cap the clip auto-stops and sends. */
const val MAX_RECORD_MS = 600_000

private sealed interface UiState {
    data object NeedPermission : UiState
    data object Denied : UiState
    data class Recording(val elapsedMs: Long) : UiState
    data object Sending : UiState
    data object Queued : UiState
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

    /** Stops the recorder and queues the clip for upload. */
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
    var state by remember { mutableStateOf<UiState>(UiState.NeedPermission) }
    var started by remember { mutableStateOf(false) }

    fun beginRecording() {
        state = UiState.Recording(0)
        activity.startRecording { msg -> state = UiState.Error(msg) }
        activity.setMaxDurationListener {
            // Cap reached: send what we have.
            try {
                activity.stopAndSend()
                state = UiState.Sending
            } catch (e: Exception) {
                state = UiState.Error("Recording failed")
            }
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

    // After a send, watch the worker: success closes the app, a blocked
    // (offline) worker reports Queued and also closes; the upload keeps
    // retrying in the background either way.
    LaunchedEffect(state) {
        if (state == UiState.Sending) {
            val wm = WorkManager.getInstance(context)
            // Give an online upload a brief chance to finish in view.
            delay(1500)
            val infos = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    wm.getWorkInfosByTag(UploadWorker.TAG).get()
                }
            } catch (e: Exception) {
                emptyList()
            }
            val active = infos.filter {
                it.state == WorkInfo.State.ENQUEUED ||
                    it.state == WorkInfo.State.RUNNING ||
                    it.state == WorkInfo.State.BLOCKED
            }
            state = if (active.isEmpty() &&
                ClipStore.pendingClipIds(context).isEmpty()
            ) {
                UiState.Sent
            } else {
                UiState.Queued
            }
            delay(1500)
            activity.finish()
        }
    }

    val (headline, subline, background) = when (val s = state) {
        is UiState.Recording -> Triple(
            "Recording",
            "${s.elapsedMs / 1000}s. Tap to stop and send.",
            Color(0xFF8E1F1F)
        )
        UiState.Sending -> Triple("Sending", "One moment.", Color.DarkGray)
        UiState.Queued -> Triple(
            "Queued",
            "It will send when a network is available.",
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
                try {
                    activity.stopAndSend()
                    state = UiState.Sending
                } catch (e: Exception) {
                    state = UiState.Error("Recording failed")
                }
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
