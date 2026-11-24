package com.connor.wearvoice

import android.content.Context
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
 * Uploads one queued clip to POST /wear/voice on the configured server. The clip id goes up with the audio; the server dedupes on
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
        val file = ClipStore.fileFor(applicationContext, clipId)
        if (!file.isFile) return Result.success() // already uploaded and deleted

        return try {
            val code = postClip(file, clipId)
            when {
                code in 200..299 -> {
                    file.delete()
                    ClipStore.recordedAtFile(applicationContext, clipId).delete()
                    Result.success()
                }
                code in 400..499 -> Result.failure()
                else -> Result.retry()
            }
        } catch (e: Exception) {
            Result.retry()
        }
    }

    private fun postClip(file: File, clipId: String): Int {
        val boundary = "wearvoice-${System.currentTimeMillis()}"
        val url = URL("${BuildConfig.API_BASE_URL}/wear/voice")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 120_000
            setRequestProperty("x-wear-token", BuildConfig.WEAR_VOICE_TOKEN)
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        // Read the stamp fresh on every attempt: it is the value
        // written once at record time, so a retry sends it verbatim.
        val recordedAtMs = ClipStore.recordedAtMs(applicationContext, clipId)
        conn.outputStream.use { out ->
            out.write(buildMultipartBody(boundary, clipId, file, recordedAtMs))
        }
        return conn.responseCode
    }

    companion object {
        const val KEY_CLIP_ID = "clip_id"
        const val TAG = "wear-voice-upload"

        /**
         * The exact multipart body POSTed to /wear/voice: clip_id, the
         * audio, and, when the clip has one, its record-time stamp.
         * No source part: the server defaults source to "watch" for
         * this app. Extracted as a pure function so tests can pin the
         * wire format the server shares with the phone app.
         */
        internal fun buildMultipartBody(
            boundary: String,
            clipId: String,
            audio: File,
            recordedAtMs: Long? = null,
        ): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            fun line(s: String) = out.write("$s\r\n".toByteArray(Charsets.UTF_8))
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
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"file\"; filename=\"$clipId.ogg\"")
            line("Content-Type: audio/ogg")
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
