package com.connor.wearvoice

/**
 * The on-device voice gate: energy VAD over 20 ms PCM chunks, the same
 * model-free approach the auto-send feature used before it was ripped
 * out (its thresholds and its failure-safety notes carry over: a too
 * high threshold fails safe, an armed gate never gets stopped by the
 * leading silence it is listening to).
 *
 * Two pure pieces so tests pin each decision separately:
 * - [ListeningGate]: consumes (time, rms) during the post-raise
 *   window. Speech is enough total speech-loud time inside the window,
 *   not a single spike. Window end without enough speech means
 *   discard; nothing is written anywhere.
 * - [SilenceStop]: consumes (time, rms) after speech is confirmed.
 *   Trailing silence since the last speech-loud chunk reaching the
 *   budget means stop. Confirm-time is armed with a speech-loud chunk
 *   already seen, so the count starts from real speech.
 */
class ListeningGate(
    private val windowMs: Long,
    private val speechRms: Float,
    private val minSpeechMs: Long = 250,
    // Captured wear data 2026-12-19: false confirms cluster at a
    // constant RMS of about 0.099 (mic gain noise or arm transient),
    // while real speech confirms at 0.019 to 0.047. Chunks louder
    // than this ceiling are not speech evidence for confirming.
    private val maxSpeechRms: Float = 0.085f,
) {
    private var startedMs = 0L
    private var speechMs = 0L
    private var lastTMs = 0L

    enum class Verdict { LISTENING, CONFIRMED, EXPIRED }

    /**
     * Feed one chunk's RMS measured over [chunkMs] of audio ending at
     * [tMs]. Returns the verdict after this chunk.
     */
    fun onChunk(tMs: Long, rms: Float, chunkMs: Long): Verdict {
        if (startedMs == 0L) startedMs = tMs
        lastTMs = tMs
        if (rms >= speechRms && rms <= maxSpeechRms) speechMs += chunkMs
        if (speechMs >= minSpeechMs) return Verdict.CONFIRMED
        if (tMs - startedMs >= windowMs) return Verdict.EXPIRED
        return Verdict.LISTENING
    }
}

class SilenceStop(private val silenceStopMs: Long) {
    private var lastLoudMs = 0L
    private var sawSpeech = false

    /** Marks the moment speech was confirmed, starting the budget. */
    fun markSpeech(tMs: Long) {
        lastLoudMs = tMs
        sawSpeech = true
    }

    /**
     * True when trailing silence since the last speech-loud chunk has
     * reached the stop budget. Chunks before any speech never stop the
     * take: the recording starts at a confirmed speech moment, and
     * stop decisions measure silence from the last loud chunk.
     */
    fun shouldStop(tMs: Long, rms: Float, speechRms: Float): Boolean {
        if (rms >= speechRms) {
            lastLoudMs = tMs
            sawSpeech = true
        }
        if (!sawSpeech) return false
        return tMs - lastLoudMs >= silenceStopMs
    }
}

/** Root-mean-square of a 16-bit PCM chunk, normalized to [-1,1]. */
fun rmsOf(chunk: ShortArray, count: Int = chunk.size): Float {
    if (count <= 0) return 0f
    var sum = 0.0
    for (i in 0 until count) {
        val v = chunk[i] / 32768.0
        sum += v * v
    }
    return kotlin.math.sqrt(sum / count).toFloat()
}
