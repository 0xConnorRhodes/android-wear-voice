package com.connor.wearvoice

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Uploads one queued clip to POST /wear/voice on the server
 * configured in the app's Settings (ServerPrefs). The clip id goes
 * up with the audio; the server dedupes on
 * it, so a retry after an ambiguous failure can never post the same
 * command twice.
 *
 * Every attempt also sends the clip's record-time stamp
 * (ClipStore.recordedAtMs, captured once when recording started) as
 * the recorded_at_ms form field; the server delivers clips in that
 * order, so a retry keeps the clip's original place in the sequence.
 *
 * Result policy: 2xx deletes the clip (done). 4xx is permanent (bad
 * token, oversized clip): fail without retrying, clip kept on disk for
 * diagnosis. 5xx and network errors retry with backoff; the network
 * constraint means WorkManager only runs the attempt when a network
 * path exists.
 */
class UploadWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val clipId = inputData.getString(KEY_CLIP_ID) ?: return Result.failure()
        // Clips arrive in either container: the MediaRecorder path
        // writes OGG, the raise-to-talk path writes WAV. A missing
        // file means the clip was already uploaded and deleted.
        val file = ClipStore.findClip(applicationContext, clipId) ?: return Result.success()

        // Read the target fresh on every attempt, so saving a server in
        // Settings applies to clips that are already queued. With no
        // server configured there is nothing to post to: fail without
        // retrying and keep the clip on disk until one is saved.
        val (baseUrl, token) = ServerPrefs.load(applicationContext)
            ?: run {
                Log.i(TAG, "no server configured; clip kept queued")
                return Result.failure()
            }

        return try {
            val code = postClip(baseUrl, token, file, clipId)
            Log.i(TAG, "upload of $clipId to $baseUrl answered $code")
            when {
                code in 200..299 -> {
                    file.delete()
                    ClipStore.recordedAtFile(applicationContext, clipId).delete()
                    Result.success()
                }
                code in 400..499 -> {
                    Log.i(TAG, "server rejected $clipId ($code); clip kept for diagnosis")
                    Result.failure()
                }
                else -> Result.retry()
            }
        } catch (e: Exception) {
            Log.i(TAG, "upload of $clipId failed: $e")
            Result.retry()
        }
    }

    private fun postClip(baseUrl: String, token: String, file: File, clipId: String): Int {
        val boundary = "wearvoice-${System.currentTimeMillis()}"
        val url = URL("$baseUrl/wear/voice")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 120_000
            setRequestProperty("x-wear-token", token)
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        // Read the stamp fresh on every attempt: it is the value
        // written once at record time, so a retry sends it verbatim.
        val recordedAtMs = ClipStore.recordedAtMs(applicationContext, clipId)
        // E2E marker (phone-parity): while
        // files/e2e_test_mode exists and is fresh, uploads carry
        // e2e_test=true so the server routes them to the syslog side
        // chat instead of Connor's main chat.
        val e2eTest = isE2eMarkerActive(
            File(applicationContext.filesDir, E2E_MARKER_FILE),
            System.currentTimeMillis(),
        )
        conn.outputStream.use { out ->
            out.write(buildMultipartBody(boundary, clipId, file, recordedAtMs, e2eTest))
        }
        return conn.responseCode
    }

    companion object {
        const val KEY_CLIP_ID = "clip_id"
        const val TAG = "wear-voice-upload"

        /** Marker file (in filesDir) that turns uploads into marked
         * e2e test sends; created/removed only by e2e scenarios over
         * ADB (run-as on the debug-signed install). */
        const val E2E_MARKER_FILE = "e2e_test_mode"

        /** A marker older than this is ignored, so a scenario killed
         * before its cleanup can never mark a real recording (phone
         * parity: same TTL the phone app uses). */
        const val E2E_MARKER_TTL_MS = 6 * 60 * 60 * 1000L

        /** True when the marker file exists and is fresh. Pure function
         * over (file, now) so tests can pin it without Android. */
        internal fun isE2eMarkerActive(marker: File, nowMs: Long): Boolean {
            if (!marker.isFile) return false
            val ageMs = nowMs - marker.lastModified()
            return ageMs in 0..E2E_MARKER_TTL_MS
        }

        /**
         * The exact multipart body POSTed to <base>/wear/voice:
         * clip_id, the audio, and, when the clip has one, its
         * record-time stamp. No source part: the server defaults
         * source to "watch" for this app. The audio filename and
         * content type derive from the clip's extension (ogg for the
         * MediaRecorder path, wav for the raise-to-talk PCM path),
         * so both container types ride the same queue and endpoint.
         * e2eTest adds the e2e_test marker field (phone parity); an
         * unmarked body keeps the historic wire format byte-for-byte.
         * Extracted as a pure function so tests can pin the wire
         * format the server shares with the phone app.
         */
        internal fun buildMultipartBody(
            boundary: String,
            clipId: String,
            audio: File,
            recordedAtMs: Long? = null,
            e2eTest: Boolean = false,
        ): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            fun line(s: String) = out.write("$s\r\n".toByteArray(Charsets.UTF_8))
            val mime = when (audio.extension.lowercase()) {
                "wav" -> "audio/wav"
                else -> "audio/ogg"
            }
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"clip_id\"")
            line("")
            line(clipId)
            if (recordedAtMs != null) {
                line("--$boundary")
                line("Content-Disposition: form-data; name=\"recorded_at_ms\"")
                line("")
                line(recordedAtMs.toString())
            }
            if (e2eTest) {
                line("--$boundary")
                line("Content-Disposition: form-data; name=\"e2e_test\"")
                line("")
                line("true")
            }
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"file\"; filename=\"$clipId.${audio.extension}\"")
            line("Content-Type: $mime")
            line("")
            audio.inputStream().use { it.copyTo(out) }
            out.write("\r\n".toByteArray(Charsets.UTF_8))
            line("--$boundary--")
            return out.toByteArray()
        }

        fun enqueue(context: Context, clipId: String) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(constraints)
                .setInputData(Data.Builder().putString(KEY_CLIP_ID, clipId).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(TAG)
                .addTag("$TAG-$clipId")
                .build()
            WorkManager.getInstance(context).enqueue(request)
        }
    }
}
