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
 *   active budget means stop, and the budget is two-stage:
 *   a take with little speech evidence (a false confirm) and a take
 *   whose wrist has lowered both end on the short budget, while a
 *   take that has accumulated real dictation keeps a much longer
 *   budget while the wrist stays raised, so natural pauses do not
 *   end it. Confirm-time is armed with a speech-loud chunk already
 *   seen, so the count starts from real speech. Speech evidence
 *   respects the same ceiling as the gate: chunks above the ceiling
 *   are transients, not speech, and never reset the budget.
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

class SilenceStop(
    /** Short budget: false-confirm guard, and the wrist-lowered stop. */
    private val silenceStopMs: Long,
    /** Long budget for a take that is clearly dictation. */
    private val dictationStopMs: Long,
    /** In-band speech time that graduates a take to dictation. */
    private val dictationArmMs: Long,
    /** Chunks above this ceiling are transients, never speech evidence. */
    private val maxSpeechRms: Float,
) {
    private var lastLoudMs = 0L
    private var sawSpeech = false
    private var speechMs = 0L

    /** The silence run (its start stamp) that already got a warning. */
    private var warnedRunMs = -1L

    /** Wrist state during the recording, fed by the detector path.
     * Cross-thread: the sensor listener writes, the audio loop reads. */
    @Volatile
    private var lowered = false

    /** Total in-band speech time seen since the confirm. */
    val totalSpeechMs: Long get() = speechMs

    /** True once the take holds enough speech to be dictation. */
    val dictationArmed: Boolean get() = speechMs >= dictationArmMs

    /** Marks the moment speech was confirmed, starting the budget. */
    fun markSpeech(tMs: Long) {
        lastLoudMs = tMs
        sawSpeech = true
    }

    /** Wrist lowered (or raised again) mid-take, from the detector. */
    fun setWristLowered(value: Boolean) {
        lowered = value
    }

    /**
     * The budget in force right now. The short budget guards two
     * cases: a take with almost no speech evidence (a false confirm
     * must not record for minutes even with the wrist held up), and a
     * take whose wrist has lowered (silence after the wrist drops is
     * the natural end of a dictation). Everything else with real
     * speech behind it runs on the long budget.
     */
    fun budgetMs(): Long = when {
        !dictationArmed -> silenceStopMs
        lowered -> silenceStopMs
        else -> dictationStopMs
    }

    enum class Signal { NONE, WARN, STOP }

    /**
     * Feed one chunk's RMS ending at [tMs]. Returns STOP when trailing
     * silence has reached the active budget, WARN once per silence run
     * shortly before a budget big enough to warn about expires, and
     * NONE otherwise. Chunks before any speech never stop the take:
     * the recording starts at a confirmed speech moment, and stop
     * decisions measure silence from the last in-band speech chunk.
     */
    fun onChunk(tMs: Long, rms: Float, speechRms: Float, chunkMs: Long = 20): Signal {
        if (rms >= speechRms && rms <= maxSpeechRms) {
            lastLoudMs = tMs
            sawSpeech = true
            speechMs += chunkMs
            warnedRunMs = -1L
            return Signal.NONE
        }
        if (!sawSpeech) return Signal.NONE
        val silence = tMs - lastLoudMs
        val budget = budgetMs()
        if (silence >= budget) return Signal.STOP
        // A warning is only meaningful when there is real lead time:
        // the short budgets (false confirm, wrist lowered) end too
        // fast to buzz about.
        if (budget >= WARN_MIN_BUDGET_MS &&
            silence >= budget - WARN_LEAD_MS &&
            warnedRunMs != lastLoudMs
        ) {
            warnedRunMs = lastLoudMs
            return Signal.WARN
        }
        return Signal.NONE
    }

    private companion object {
        /** Warn this long before an impending stop. */
        const val WARN_LEAD_MS = 1200L

        /** Budgets below this end too fast for a warning to help. */
        const val WARN_MIN_BUDGET_MS = 2500L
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
