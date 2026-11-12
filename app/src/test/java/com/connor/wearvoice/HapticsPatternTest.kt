package com.connor.wearvoice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Haptic cue patterns (v7 shapes, v8 model): cues are data
 * (pulses, length, gap) computed into VibrationEffect waveforms. The
 * defaults must equal the exact v7 cues, presets must match the
 * settings UI list, and custom values must clamp/snap to the stepper
 * grid.
 */
class HapticsPatternTest {

    @Test
    fun waveformForOnePulse() {
        assertArrayEquals(
            longArrayOf(0, 60),
            HapticPattern(1, 60, 60).waveformTimings(),
        )
    }

    @Test
    fun waveformForTwoPulses() {
        assertArrayEquals(
            longArrayOf(0, 45, 60, 45),
            HapticPattern(2, 45, 60).waveformTimings(),
        )
    }

    @Test
    fun waveformForThreePulses() {
        assertArrayEquals(
            longArrayOf(0, 45, 60, 45, 60, 45),
            HapticPattern(3, 45, 60).waveformTimings(),
        )
    }

    @Test
    fun offPatternHasNoWaveform() {
        assertTrue(HapticPattern.OFF.isOff)
        assertEquals(0, HapticPattern.OFF.waveformTimings().size)
        assertEquals(0L, HapticPattern.OFF.totalMs())
    }

    @Test
    fun defaultsAreExactlyTheV7Cues() {
        // Start: one 60 ms pulse. End: two 45 ms pulses, 60 ms gap.
        assertArrayEquals(
            longArrayOf(0, 60),
            HapticPatterns.DEFAULT_START.waveformTimings(),
        )
        assertArrayEquals(
            longArrayOf(0, 45, 60, 45),
            HapticPatterns.DEFAULT_END.waveformTimings(),
        )
        // The legacy v7 constants still describe the same shapes.
        assertEquals(HapticPatterns.READY_MS, HapticPatterns.DEFAULT_START.lengthMs)
        assertArrayEquals(HapticPatterns.STOPPED_TIMINGS, HapticPatterns.DEFAULT_END.waveformTimings())
    }

    @Test
    fun settingsEntryCueIsFixedTriple() {
        assertArrayEquals(
            longArrayOf(0, 45, 60, 45, 60, 45),
            HapticPatterns.SETTINGS_ENTRY.waveformTimings(),
        )
        assertArrayEquals(HapticPatterns.SETTINGS_TIMINGS, HapticPatterns.SETTINGS_ENTRY.waveformTimings())
    }

    @Test
    fun defaultCuesAreDistinguishable() {
        assertTrue(HapticPatterns.DEFAULT_END.totalMs() > HapticPatterns.DEFAULT_START.totalMs())
        assertTrue(HapticPatterns.SETTINGS_ENTRY.totalMs() > HapticPatterns.DEFAULT_END.totalMs())
    }

    @Test
    fun presetsMatchTheSpec() {
        assertEquals(
            listOf("Off", "Short", "Medium", "Long", "Double", "Triple"),
            HapticPreset.ALL.map { it.name },
        )
        assertEquals(HapticPattern(0, 0, 0), HapticPreset.OFF.pattern)
        assertEquals(HapticPattern(1, 30, 60), HapticPreset.SHORT.pattern)
        assertEquals(HapticPattern(1, 60, 60), HapticPreset.MEDIUM.pattern)
        assertEquals(HapticPattern(1, 120, 60), HapticPreset.LONG.pattern)
        assertEquals(HapticPattern(2, 45, 60), HapticPreset.DOUBLE.pattern)
        assertEquals(HapticPattern(3, 45, 60), HapticPreset.TRIPLE.pattern)
    }

    @Test
    fun defaultsMatchPresets() {
        assertEquals(HapticPreset.MEDIUM, HapticPatterns.DEFAULT_START.matchingPreset())
        assertEquals(HapticPreset.DOUBLE, HapticPatterns.DEFAULT_END.matchingPreset())
    }

    @Test
    fun nonPresetPatternIsCustom() {
        val custom = HapticPattern(2, 60, 60)
        assertNull(custom.matchingPreset())
        assertEquals("Custom", custom.selectionName())
        assertEquals("Medium", HapticPatterns.DEFAULT_START.selectionName())
    }

    @Test
    fun clampingSnapsToTheStepperGrid() {
        // Pulses clamp to 0..3.
        assertEquals(3, HapticPattern(9, 60, 60).clamped().pulses)
        assertEquals(0, HapticPattern(-1, 60, 60).clamped().pulses)
        // Length clamps to 15..150 and snaps to 15 ms steps.
        assertEquals(150L, HapticPattern(1, 999, 60).clamped().lengthMs)
        assertEquals(15L, HapticPattern(1, 1, 60).clamped().lengthMs)
        assertEquals(45L, HapticPattern(1, 50, 60).clamped().lengthMs)
        assertEquals(60L, HapticPattern(1, 53, 60).clamped().lengthMs)
        // Gap clamps to 30..150 and snaps to 30 ms steps.
        assertEquals(30L, HapticPattern(2, 45, 1).clamped().gapMs)
        assertEquals(150L, HapticPattern(2, 45, 999).clamped().gapMs)
        assertEquals(60L, HapticPattern(2, 45, 50).clamped().gapMs)
        // A pattern already on the grid is unchanged by clamping.
        assertEquals(HapticPattern(2, 45, 60), HapticPattern(2, 45, 60).clamped())
        // Off stays off (pulses clamp at 0) even with meaningless fields.
        assertTrue(HapticPattern(0, 45, 60).clamped().isOff)
    }
}
