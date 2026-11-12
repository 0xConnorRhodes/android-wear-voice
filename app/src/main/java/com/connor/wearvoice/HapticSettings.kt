package com.connor.wearvoice

import android.content.Context

/** Which cue a settings editor screen is configuring. */
internal enum class CueKind(val title: String) {
    START("Start cue"),
    END("End cue"),
}

/**
 * One haptic cue as data: [pulses] pulses of [lengthMs] each, separated
 * by [gapMs] pauses. pulses == 0 is Off (no vibration, and the stored
 * length/gap are then meaningless). This is the single model behind the
 * presets, the custom steppers, the saved preferences, and the actual
 * vibration, so what the settings screen shows is exactly what plays.
 */
internal data class HapticPattern(
    val pulses: Int,
    val lengthMs: Long,
    val gapMs: Long,
) {
    val isOff: Boolean get() = pulses <= 0

    /** VibrationEffect waveform timings: delay 0, then pulse/gap pairs. */
    fun waveformTimings(): LongArray {
        if (isOff) return longArrayOf()
        val timings = LongArray(1 + pulses + (pulses - 1))
        timings[0] = 0L
        var i = 1
        repeat(pulses) { p ->
            timings[i++] = lengthMs
            if (p < pulses - 1) timings[i++] = gapMs
        }
        return timings
    }

    fun totalMs(): Long = waveformTimings().sum()

    /** Short human summary for the settings rows, e.g. "2 x 45 ms". */
    fun describe(): String = when {
        isOff -> "Off"
        pulses == 1 -> "1 x $lengthMs ms"
        else -> "$pulses x $lengthMs ms, $gapMs ms gap"
    }

    /**
     * The preset this pattern exactly matches, or null when it is a
     * custom pattern. Selection in the settings UI is derived from this:
     * a saved pattern that equals a preset IS that preset; anything else
     * is Custom. There is no separate "selection" stored anywhere.
     */
    fun matchingPreset(): HapticPreset? = HapticPreset.ALL.firstOrNull { it.pattern == this }

    fun selectionName(): String = matchingPreset()?.name ?: "Custom"

    /**
     * Clamp and snap arbitrary values onto the custom stepper grid:
     * pulses 1-3 (0 stays 0 = Off), length 15-150 ms in 15 ms steps,
     * gap 30-150 ms in 30 ms steps.
     */
    fun clamped(): HapticPattern = HapticPattern(
        pulses = pulses.coerceIn(0, MAX_PULSES),
        lengthMs = snap(lengthMs, LENGTH_STEP_MS, LENGTH_MIN_MS, LENGTH_MAX_MS),
        gapMs = snap(gapMs, GAP_STEP_MS, GAP_MIN_MS, GAP_MAX_MS),
    )

    companion object {
        val OFF = HapticPattern(0, 0, 0)

        const val MAX_PULSES = 3
        const val LENGTH_MIN_MS = 15L
        const val LENGTH_MAX_MS = 150L
        const val LENGTH_STEP_MS = 15L
        const val GAP_MIN_MS = 30L
        const val GAP_MAX_MS = 150L
        const val GAP_STEP_MS = 30L

        fun snap(value: Long, step: Long, min: Long, max: Long): Long {
            val snapped = ((value + step / 2) / step) * step
            return snapped.coerceIn(min, max)
        }
    }
}

/** The fixed preset list offered for each cue, in display order. */
internal data class HapticPreset(val name: String, val pattern: HapticPattern) {
    companion object {
        val OFF = HapticPreset("Off", HapticPattern.OFF)
        val SHORT = HapticPreset("Short", HapticPattern(1, 30, 60))
        val MEDIUM = HapticPreset("Medium", HapticPattern(1, 60, 60))
        val LONG = HapticPreset("Long", HapticPattern(1, 120, 60))
        val DOUBLE = HapticPreset("Double", HapticPattern(2, 45, 60))
        val TRIPLE = HapticPreset("Triple", HapticPattern(3, 45, 60))
        val ALL = listOf(OFF, SHORT, MEDIUM, LONG, DOUBLE, TRIPLE)
    }
}

/**
 * Persistence for the two configurable cues: plain SharedPreferences,
 * no new permissions, no database. Keys are per cue
 * (start_pulses / start_length_ms / start_gap_ms, end_*); a cue with no
 * saved pulses key falls back to its default (Double for both cues
 * since v9). Saving a pattern is
 * the whole selection model: the settings UI derives preset-vs-custom
 * from the saved values (see HapticPattern.matchingPreset).
 */
internal object HapticPrefs {
    private const val FILE = "haptics"

    private fun key(cue: CueKind, field: String) =
        (if (cue == CueKind.START) "start" else "end") + "_" + field

    fun defaultFor(cue: CueKind): HapticPattern = when (cue) {
        CueKind.START -> HapticPatterns.DEFAULT_START
        CueKind.END -> HapticPatterns.DEFAULT_END
    }

    fun load(context: Context, cue: CueKind): HapticPattern {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (!prefs.contains(key(cue, "pulses"))) return defaultFor(cue)
        return HapticPattern(
            pulses = prefs.getInt(key(cue, "pulses"), 0),
            lengthMs = prefs.getLong(key(cue, "length_ms"), 0),
            gapMs = prefs.getLong(key(cue, "gap_ms"), 0),
        )
    }

    fun save(context: Context, cue: CueKind, pattern: HapticPattern) {
        val p = pattern.clamped()
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(key(cue, "pulses"), p.pulses)
            .putLong(key(cue, "length_ms"), p.lengthMs)
            .putLong(key(cue, "gap_ms"), p.gapMs)
            .apply()
    }

    /** Clear both cues back to the defaults (Double for both since v9). */
    fun reset(context: Context) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
