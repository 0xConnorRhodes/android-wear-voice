package com.connor.wearvoice

import android.content.Context

/**
 * Raise-to-talk tuning parameters. Threshold iterations must not need a
 * release, so every knob here is adjustable two ways without a rebuild:
 * through the Diagnostics screen (read-only display) plus the exported
 * set-tuning broadcast (DiagnosticsReceiver), and through plain
 * SharedPreferences that both surfaces share.
 *
 * Values are clamped on every write so an ADB typo can never push the
 * detector or the voice gate into a state that never arms or never
 * stops. The defaults are the v13 starting points; the dataset of
 * labeled sensor windows (Diagnostics.trace) is what future iterations
 * tune against.
 */
object TuningPrefs {
    /** One tuning snapshot. Plain data so tests can construct it directly. */
    data class Tuning(
        /** Screen-normal gravity tilt that counts as "raised" (0..1). */
        val raiseThreshold: Float,
        /** Screen-normal tilt below which the wrist counts lowered again. */
        val lowerThreshold: Float,
        /** How long the raised orientation must hold before arming. */
        val raiseHoldMs: Long,
        /** How long the lowered orientation must hold before re-arm. */
        val minDownMs: Long,
        /** The post-raise listening window for the first words. */
        val listeningWindowMs: Long,
        /** RMS above which an audio chunk counts as speech. */
        val speechRms: Float,
        /** RMS above which a chunk is no longer speech evidence:
         * flat loud floors and arm transients are not speech. */
        val speechCeilingRms: Float,
        /** How far the loud level must clear the window's measured
         * quiet floor (as a ratio) before speech confirms. */
        val speechSwingRatio: Float,
        /** Trailing silence that stops a confirmed recording: the
         * short budget (false confirms, wrist lowered). */
        val silenceStopMs: Long,
        /** Trailing silence that stops a take once it holds real
         * dictation (dictationArmMs of speech or more). */
        val dictationStopMs: Long,
        /** In-band speech time that graduates a take to dictation. */
        val dictationArmMs: Long,
        /** Pre-speech ring buffer kept in memory at arm time. */
        val prespeechBufferMs: Long,
        /** Twist trigger: angular speed (rad/s) that may open a
         * candidate stroke. */
        val twistStartGyro: Float = 3.0f,
        /** Speed the stroke must keep while its angle accumulates.
         * Reversals pass through this floor and abort the candidate. */
        val twistKeepGyro: Float = 1.5f,
        /** Max |axis . gravity| for the stroke axis: a twist turns
         * about the horizontal forearm axis, walking about the
         * vertical. */
        val twistAxisMaxDot: Float = 0.35f,
        /** Min axis consistency (axis . current gyro direction) for
         * the angle to keep accumulating. */
        val twistAxisKeepDot: Float = 0.5f,
        /** Integrated rotation that completes a twist (degrees). */
        val twistAngleDeg: Float = 60f,
        /** The stroke must reach the angle within this window. */
        val twistWindowMs: Long = 600L,
        /** Speed under which the motion counts as settled. */
        val twistSettleGyro: Float = 0.8f,
        /** How long the settle speed must hold before the twist fires. */
        val twistSettleHoldMs: Long = 150L,
        /** Settle fallback: fire anyway this long after the angle
         * threshold, settled or not. */
        val twistSettleDeadlineMs: Long = 1000L,
        /** Dead time after a toggle: the return half of the same
         * motion cannot fire again. */
        val twistRefractoryMs: Long = 2000L,
        /** In-band speech a twist take needs before a stop sends it
         * instead of discarding noise. */
        val twistMinSpeechMs: Long = 250L,
    )

    private const val FILE = "tuning"

    const val KEY_RAISE_THRESHOLD = "raise_threshold"
    const val KEY_LOWER_THRESHOLD = "lower_threshold"
    const val KEY_RAISE_HOLD_MS = "raise_hold_ms"
    const val KEY_MIN_DOWN_MS = "min_down_ms"
    const val KEY_LISTENING_WINDOW_MS = "listening_window_ms"
    const val KEY_SPEECH_RMS = "speech_rms"
    const val KEY_SPEECH_CEILING_RMS = "speech_ceiling_rms"
    const val KEY_SPEECH_SWING_RATIO = "speech_swing_ratio"
    const val KEY_SILENCE_STOP_MS = "silence_stop_ms"
    const val KEY_DICTATION_STOP_MS = "dictation_stop_ms"
    const val KEY_DICTATION_ARM_MS = "dictation_arm_ms"
    const val KEY_PRESPEECH_BUFFER_MS = "prespeech_buffer_ms"
    const val KEY_TWIST_START_GYRO = "twist_start_gyro"
    const val KEY_TWIST_KEEP_GYRO = "twist_keep_gyro"
    const val KEY_TWIST_AXIS_MAX_DOT = "twist_axis_max_dot"
    const val KEY_TWIST_AXIS_KEEP_DOT = "twist_axis_keep_dot"
    const val KEY_TWIST_ANGLE_DEG = "twist_angle_deg"
    const val KEY_TWIST_WINDOW_MS = "twist_window_ms"
    const val KEY_TWIST_SETTLE_GYRO = "twist_settle_gyro"
    const val KEY_TWIST_SETTLE_HOLD_MS = "twist_settle_hold_ms"
    const val KEY_TWIST_SETTLE_DEADLINE_MS = "twist_settle_deadline_ms"
    const val KEY_TWIST_REFRACTORY_MS = "twist_refractory_ms"
    const val KEY_TWIST_MIN_SPEECH_MS = "twist_min_speech_ms"

    /** Defaults, also the reset target. */
    val DEFAULTS = Tuning(
        raiseThreshold = 0.45f,
        lowerThreshold = 0.30f,
        raiseHoldMs = 200L,
        minDownMs = 500L,
        listeningWindowMs = 3000L,
        speechRms = 0.016f,
        speechCeilingRms = 0.085f,
        speechSwingRatio = 1.8f,
        silenceStopMs = 1800L,
        dictationStopMs = 8000L,
        dictationArmMs = 2000L,
        prespeechBufferMs = 2000L,
    )

    fun load(context: Context): Tuning {
        val p = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val d = DEFAULTS
        return Tuning(
            raiseThreshold = p.getFloat(KEY_RAISE_THRESHOLD, d.raiseThreshold),
            lowerThreshold = p.getFloat(KEY_LOWER_THRESHOLD, d.lowerThreshold),
            raiseHoldMs = p.getLong(KEY_RAISE_HOLD_MS, d.raiseHoldMs),
            minDownMs = p.getLong(KEY_MIN_DOWN_MS, d.minDownMs),
            listeningWindowMs = p.getLong(KEY_LISTENING_WINDOW_MS, d.listeningWindowMs),
            speechRms = p.getFloat(KEY_SPEECH_RMS, d.speechRms),
            speechCeilingRms = p.getFloat(KEY_SPEECH_CEILING_RMS, d.speechCeilingRms),
            speechSwingRatio = p.getFloat(KEY_SPEECH_SWING_RATIO, d.speechSwingRatio),
            silenceStopMs = p.getLong(KEY_SILENCE_STOP_MS, d.silenceStopMs),
            dictationStopMs = p.getLong(KEY_DICTATION_STOP_MS, d.dictationStopMs),
            dictationArmMs = p.getLong(KEY_DICTATION_ARM_MS, d.dictationArmMs),
            prespeechBufferMs = p.getLong(KEY_PRESPEECH_BUFFER_MS, d.prespeechBufferMs),
            twistStartGyro = p.getFloat(KEY_TWIST_START_GYRO, d.twistStartGyro),
            twistKeepGyro = p.getFloat(KEY_TWIST_KEEP_GYRO, d.twistKeepGyro),
            twistAxisMaxDot = p.getFloat(KEY_TWIST_AXIS_MAX_DOT, d.twistAxisMaxDot),
            twistAxisKeepDot = p.getFloat(KEY_TWIST_AXIS_KEEP_DOT, d.twistAxisKeepDot),
            twistAngleDeg = p.getFloat(KEY_TWIST_ANGLE_DEG, d.twistAngleDeg),
            twistWindowMs = p.getLong(KEY_TWIST_WINDOW_MS, d.twistWindowMs),
            twistSettleGyro = p.getFloat(KEY_TWIST_SETTLE_GYRO, d.twistSettleGyro),
            twistSettleHoldMs = p.getLong(KEY_TWIST_SETTLE_HOLD_MS, d.twistSettleHoldMs),
            twistSettleDeadlineMs = p.getLong(KEY_TWIST_SETTLE_DEADLINE_MS, d.twistSettleDeadlineMs),
            twistRefractoryMs = p.getLong(KEY_TWIST_REFRACTORY_MS, d.twistRefractoryMs),
            twistMinSpeechMs = p.getLong(KEY_TWIST_MIN_SPEECH_MS, d.twistMinSpeechMs),
        )
    }

    /**
     * Sets one key by name with clamping. Returns the effective value
     * as a display string, or null when the key is unknown. Both the
     * Settings display and the ADB broadcast funnel through here, so
     * clamping is enforced on every write path.
     */
    fun set(context: Context, key: String, rawValue: String): String? {
        val value = rawValue.toFloatOrNull() ?: return null
        val p = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
        val applied: String = when (key) {
            KEY_RAISE_THRESHOLD -> {
                val v = clampFloat(value, 0.30f, 0.80f)
                p.putFloat(KEY_RAISE_THRESHOLD, v); "$v"
            }
            KEY_LOWER_THRESHOLD -> {
                val v = clampFloat(value, 0.05f, 0.30f)
                p.putFloat(KEY_LOWER_THRESHOLD, v); "$v"
            }
            KEY_RAISE_HOLD_MS -> {
                val v = clampLong(value.toLong(), 200L, 1500L)
                p.putLong(KEY_RAISE_HOLD_MS, v); "${v}ms"
            }
            KEY_MIN_DOWN_MS -> {
                val v = clampLong(value.toLong(), 500L, 5000L)
                p.putLong(KEY_MIN_DOWN_MS, v); "${v}ms"
            }
            KEY_LISTENING_WINDOW_MS -> {
                val v = clampLong(value.toLong(), 1500L, 6000L)
                p.putLong(KEY_LISTENING_WINDOW_MS, v); "${v}ms"
            }
            KEY_SPEECH_RMS -> {
                val v = clampFloat(value, 0.005f, 0.15f)
                p.putFloat(KEY_SPEECH_RMS, v); "$v"
            }
            KEY_SPEECH_CEILING_RMS -> {
                val v = clampFloat(value, 0.05f, 0.30f)
                p.putFloat(KEY_SPEECH_CEILING_RMS, v); "$v"
            }
            KEY_SPEECH_SWING_RATIO -> {
                val v = clampFloat(value, 1.2f, 4.0f)
                p.putFloat(KEY_SPEECH_SWING_RATIO, v); "$v"
            }
            KEY_SILENCE_STOP_MS -> {
                val v = clampLong(value.toLong(), 800L, 4000L)
                p.putLong(KEY_SILENCE_STOP_MS, v); "${v}ms"
            }
            KEY_DICTATION_STOP_MS -> {
                val v = clampLong(value.toLong(), 4000L, 20000L)
                p.putLong(KEY_DICTATION_STOP_MS, v); "${v}ms"
            }
            KEY_DICTATION_ARM_MS -> {
                val v = clampLong(value.toLong(), 500L, 5000L)
                p.putLong(KEY_DICTATION_ARM_MS, v); "${v}ms"
            }
            KEY_PRESPEECH_BUFFER_MS -> {
                val v = clampLong(value.toLong(), 1000L, 3000L)
                p.putLong(KEY_PRESPEECH_BUFFER_MS, v); "${v}ms"
            }
            KEY_TWIST_START_GYRO -> {
                val v = clampFloat(value, 1.5f, 8f)
                p.putFloat(KEY_TWIST_START_GYRO, v); "$v"
            }
            KEY_TWIST_KEEP_GYRO -> {
                val v = clampFloat(value, 0.5f, 4f)
                p.putFloat(KEY_TWIST_KEEP_GYRO, v); "$v"
            }
            KEY_TWIST_AXIS_MAX_DOT -> {
                val v = clampFloat(value, 0.1f, 0.7f)
                p.putFloat(KEY_TWIST_AXIS_MAX_DOT, v); "$v"
            }
            KEY_TWIST_AXIS_KEEP_DOT -> {
                val v = clampFloat(value, 0.2f, 0.9f)
                p.putFloat(KEY_TWIST_AXIS_KEEP_DOT, v); "$v"
            }
            KEY_TWIST_ANGLE_DEG -> {
                val v = clampFloat(value, 30f, 120f)
                p.putFloat(KEY_TWIST_ANGLE_DEG, v); "${v}deg"
            }
            KEY_TWIST_WINDOW_MS -> {
                val v = clampLong(value.toLong(), 300L, 1200L)
                p.putLong(KEY_TWIST_WINDOW_MS, v); "${v}ms"
            }
            KEY_TWIST_SETTLE_GYRO -> {
                val v = clampFloat(value, 0.2f, 2f)
                p.putFloat(KEY_TWIST_SETTLE_GYRO, v); "$v"
            }
            KEY_TWIST_SETTLE_HOLD_MS -> {
                val v = clampLong(value.toLong(), 50L, 500L)
                p.putLong(KEY_TWIST_SETTLE_HOLD_MS, v); "${v}ms"
            }
            KEY_TWIST_SETTLE_DEADLINE_MS -> {
                val v = clampLong(value.toLong(), 300L, 3000L)
                p.putLong(KEY_TWIST_SETTLE_DEADLINE_MS, v); "${v}ms"
            }
            KEY_TWIST_REFRACTORY_MS -> {
                val v = clampLong(value.toLong(), 500L, 5000L)
                p.putLong(KEY_TWIST_REFRACTORY_MS, v); "${v}ms"
            }
            KEY_TWIST_MIN_SPEECH_MS -> {
                val v = clampLong(value.toLong(), 100L, 2000L)
                p.putLong(KEY_TWIST_MIN_SPEECH_MS, v); "${v}ms"
            }
            else -> return null
        }
        p.apply()
        // Tuning used to apply only at the next service start, which
        // made every ADB iteration need a force-stop. The running
        // detector picks the new values up immediately instead. Each
        // session reloads TuningPrefs at its own start, so the voice
        // gate needs no extra plumbing.
        RaiseToTalkService.reloadRunningDetector()
        return applied
    }

    fun clear(context: Context) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun clampFloat(v: Float, min: Float, max: Float): Float = v.coerceIn(min, max)
    private fun clampLong(v: Long, min: Long, max: Long): Long = v.coerceIn(min, max)
}
