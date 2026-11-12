package com.connor.wearvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The haptic cue shapes (v7): the ready cue and the stopped cue must
 * stay distinct from each other and both brief, so the whole flow
 * (launch, dictate, tap to send) works without looking at the watch.
 */
class HapticsPatternTest {

    @Test
    fun readyCueIsASingleBriefPulse() {
        assertTrue("ready cue must be brief", HapticPatterns.READY_MS in 1..100)
    }

    @Test
    fun stoppedCueIsTwoBriefPulses() {
        // Waveform: delay, vibrate, pause, vibrate.
        assertEquals(4, HapticPatterns.STOPPED_TIMINGS.size)
        assertEquals(0L, HapticPatterns.STOPPED_TIMINGS[0])
        assertTrue(HapticPatterns.STOPPED_TIMINGS[1] in 1..100)
        assertTrue(HapticPatterns.STOPPED_TIMINGS[2] in 1..100)
        assertTrue(HapticPatterns.STOPPED_TIMINGS[3] in 1..100)
        assertTrue(
            "stopped cue total must be brief",
            HapticPatterns.STOPPED_TIMINGS.sum() <= 250,
        )
    }

    @Test
    fun cuesAreDistinguishable() {
        // Ready is a single pulse; stopped totals longer and pulses twice.
        assertTrue(HapticPatterns.STOPPED_TIMINGS.sum() > HapticPatterns.READY_MS)
    }
}
