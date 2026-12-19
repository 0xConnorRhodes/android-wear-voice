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
 *   not a single spike, and the evidence itself is shaped like speech.
 *   Two independent checks guard the confirm:
 *   1. The evidence band: speech time counts only chunks in
 *      [speechRms, maxSpeechRms]. Chunks above the ceiling are not
 *      speech evidence, however long they last, so a flat loud floor
 *      (mic AGC noise, haptic buzz, an arm transient) can never
 *      accumulate time, and a buzz that stops mid-window cannot hand
 *      its loud moments to whatever quiet follows.
 *   2. Speech-like variation: the window's loudest chunk must clear
 *      its measured quiet floor by the swing ratio. Real speech
 *      swings; flat noise of any amplitude does not. This is what
 *      kills in-band flat floors (a fan, a hum) that the ceiling
 *      never sees.
 *   The captured wear data that forced both: clips transcribing as a
 *   bare period confirmed at a constant RMS of 0.086-0.099, above real
 *   speech peaks (0.019-0.047), so amplitude alone cannot separate
 *   them, only the shape can.
 *   Window end without enough speech-shaped evidence means discard;
 *   nothing is written anywhere.
 * - [SilenceStop]: consumes (time, rms) after speech is confirmed.
 *   Trailing silence since the last speech-loud chunk reaching the
 *   budget means stop. Confirm-time is armed with a speech-loud chunk
 *   already seen, so the count starts from real speech.
 */
class ListeningGate(
    private val windowMs: Long,
    private val speechRms: Float,
    private val minSpeechMs: Long = 250,
    /** Chunks louder than this are not speech evidence (ceiling). */
    private val maxSpeechRms: Float = 0.085f,
    /** How far the loudest chunk must clear the measured floor (ratio). */
    private val swingRatio: Float = 1.8f,
) {
    // -1 = unset; 0 is a legal first-chunk time (test clocks start
    // there), so the sentinel must not collide with it.
    private var startedMs = -1L
    private var speechMs = 0L
    private var maxRms = 0f
    private var minRms = Float.MAX_VALUE

    /** Loudest chunk so far, for the discard diagnostics. */
    val observedMaxRms: Float get() = maxRms

    /** Quietest non-silent chunk so far (the measured floor), for the
     * discard diagnostics. 0 when only digital silence was seen. */
    val observedFloorRms: Float get() = if (minRms == Float.MAX_VALUE) 0f else minRms

    /**
     * The chunk RMS series seen so far, 20 ms apart. Persisted with
     * the labeled window so the export shows the energy SHAPE a
     * confirm or discard decided on: a flat series is a noise floor,
     * a varying one is speech. Confirm RMS alone cannot tell label
     * speech from a moved noise floor; the series can.
     */
    val rmsSeries: List<Float> get() = rmsTrace.toList()

    private val rmsTrace = ArrayDeque<Float>()

    private fun rememberRms(rms: Float) {
        rmsTrace.addLast(rms)
        while (rmsTrace.size > RMS_SERIES_MAX) rmsTrace.removeFirst()
    }

    private companion object {
        /** 6 s window = 300 chunks; cap leaves headroom for a wider
         * ADB-tuned window without unbounded growth. */
        const val RMS_SERIES_MAX = 600
    }

    enum class Verdict { LISTENING, CONFIRMED, EXPIRED }

    /**
     * Feed one chunk's RMS measured over [chunkMs] of audio ending at
     * [tMs]. Returns the verdict after this chunk.
     */
    fun onChunk(tMs: Long, rms: Float, chunkMs: Long): Verdict {
        if (startedMs < 0L) startedMs = tMs
        rememberRms(rms)
        if (rms > maxRms) maxRms = rms
        // Exact zeros are a mic/HAL artifact, not a physical level:
        // letting one into the floor estimate would make any constant
        // signal look like it swings. Room tone sits above 0.001.
        if (rms >= 0.001f && rms < minRms) minRms = rms
        if (rms >= speechRms && rms <= maxSpeechRms) speechMs += chunkMs
        if (speechMs >= minSpeechMs && swingsLikeSpeech()) return Verdict.CONFIRMED
        if (tMs - startedMs >= windowMs) return Verdict.EXPIRED
        return Verdict.LISTENING
    }

    /**
     * Speech-like variation: the loud level must stand clear of the
     * quiet level the window itself measured. Constant noise at any
     * amplitude fails this, which is the point: the false-confirm
     * floor (0.099) was louder than real speech (0.02-0.05), so only
     * the shape separates them.
     */
    private fun swingsLikeSpeech(): Boolean {
        if (minRms == Float.MAX_VALUE) return false
        return maxRms >= minRms * swingRatio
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
