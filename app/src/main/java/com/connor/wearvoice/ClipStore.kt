package com.connor.wearvoice

import android.content.Context
import java.io.File
import java.util.UUID

/**
 * On-disk queue of recorded clips waiting to upload. A clip lives in
 * filesDir/pending/<clipId>.ogg from the moment recording stops until
 * the upload worker confirms the server accepted it, so a clip survives
 * the app closing, the watch rebooting, and long offline stretches.
 */
object ClipStore {
    fun pendingDir(context: Context): File =
        File(context.filesDir, "pending").apply { mkdirs() }

    fun newClipId(): String = UUID.randomUUID().toString()

    fun fileFor(context: Context, clipId: String): File =
        File(pendingDir(context), "$clipId.ogg")

    /** Raise-to-talk clips are PCM WAV (WavClipWriter). */
    fun wavFileFor(context: Context, clipId: String): File =
        File(pendingDir(context), "$clipId.wav")

    /** The clip file in whichever container exists, or null when the
     * clip is already gone (uploaded and deleted). */
    fun findClip(context: Context, clipId: String): File? {
        val ogg = fileFor(context, clipId)
        if (ogg.isFile) return ogg
        val wav = wavFileFor(context, clipId)
        if (wav.isFile) return wav
        return null
    }

    fun recordedAtFile(context: Context, clipId: String): File =
        File(pendingDir(context), "$clipId.recorded_at")

    /**
     * Stamps the clip with the moment recording started (device wall
     * clock, epoch millis). Written once, at record time, and never
     * rewritten: every upload attempt, the first try and every
     * WorkManager retry, reads this same value back and sends it as
     * recorded_at_ms, so the server delivers clips in the order they
     * were recorded, not the order uploads happen to complete.
     */
    fun stampRecordedAt(context: Context, clipId: String, recordedAtMs: Long) {
        recordedAtFile(context, clipId).writeText(recordedAtMs.toString())
    }

    /** The stamp written at record time, or null for clips recorded
     * before stamps existed (their uploads omit the field and the
     * server falls back to arrival order). */
    fun recordedAtMs(context: Context, clipId: String): Long? =
        try {
            recordedAtFile(context, clipId)
                .takeIf { it.isFile }
                ?.readText()
                ?.trim()
                ?.toLongOrNull()
        } catch (e: Exception) {
            null
        }

    fun pendingClipIds(context: Context): List<String> =
        pendingDir(context).listFiles()
            ?.filter { it.isFile && it.extension == "ogg" }
            ?.map { it.nameWithoutExtension }
            ?: emptyList()
}
