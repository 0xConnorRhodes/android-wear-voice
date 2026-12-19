package com.connor.wearvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The detector state machine over synthetic traces: raise, lower,
 * re-raise, walking-like motion, already-raised start. These are the
 * same shapes the replayed captured windows exercise end to end.
 */
class RaiseDetectorTest {

    private val tuning = TuningPrefs.DEFAULTS

    private fun sample(
        tMs: Long,
        gzNorm: Float,
        onBody: Boolean = true,
        screen: Boolean = false,
        mic: Boolean = true,
        recording: Boolean = false,
        dnd: Boolean = false,
        gyro: Float = 0f,
    ) = DetectorSample(
        tMs = tMs, gzNorm = gzNorm, gyroMag = gyro,
        onBody = onBody, screenInteractive = screen,
        dndBlocked = dnd, micAvailable = mic, recording = recording,
    )

    @Test
    fun `never armed before a lowered period is seen`() {
        // Already-raised trace: the service started with the arm up.
        val d = RaiseDetector(tuning)
        var t = 0L
        repeat(100) {
            val dec = d.onSample(sample(t, gzNorm = 0.8f))
            assertFalse("armed at t=$t", dec.arm)
            t += 60
        }
    }

    @Test
    fun `raise without a lowered period reports itself instead of vanishing`() {
        // The silent-miss fix: a raise that completes with no lowered
        // period before it (service start or tuning reload with the
        // arm up) must surface as raiseWithoutDown, never arm, and
        // fire exactly once for that raise.
        val d = RaiseDetector(tuning)
        var t = 0L
        var reported = 0
        var armed = false
        // Hold the raised orientation well past raiseHoldMs.
        while (t < 2000) {
            val dec = d.onSample(sample(t, 0.8f))
            if (dec.arm) armed = true
            if (dec.raiseWithoutDown) reported++
            t += 60
        }
        assertFalse(armed)
        assertEquals(1, reported)
        // And after it does see a lowered period, a raise arms normally.
        while (t < 4000) {
            d.onSample(sample(t, 0.05f))
            t += 60
        }
        var armedAfter = false
        while (t < 6000) {
            if (d.onSample(sample(t, 0.8f)).arm) armedAfter = true
            t += 60
        }
        assertTrue(armedAfter)
    }

    @Test
    fun `raise after lowered period arms exactly once`() {
        val d = RaiseDetector(tuning)
        var t = 0L
        // Lowered and held (well past minDownMs).
        while (t < 3000) {
            d.onSample(sample(t, 0.05f))
            t += 60
        }
        // Raise: gz rises over the threshold and stays high.
        var armed = false
        var armCount = 0
        while (t < 6000) {
            val dec = d.onSample(sample(t, 0.7f))
            if (dec.arm) {
                armed = true
                armCount++
            }
            t += 60
        }
        assertTrue("never armed", armed)
        assertEquals(1, armCount)
    }

    @Test
    fun `arm requires the raised orientation to hold`() {
        // Walking-like: gz oscillates across the raise threshold but
        // never holds raiseHoldMs.
        val d = RaiseDetector(tuning)
        var t = 0L
        while (t < 3000) {
            d.onSample(sample(t, 0.05f))
            t += 60
        }
        var tRaise = 3000L
        var up = true
        while (tRaise < 6000) {
            d.onSample(sample(tRaise, if (up) 0.7f else 0.3f))
            up = !up
            tRaise += 60
        }
        // A final stable "raise" shorter than raiseHoldMs must not arm.
        val dec = d.onSample(sample(6000, 0.7f))
        assertFalse(dec.arm)
        assertFalse(dec.blocked)
    }

    @Test
    fun `re-arm only after the wrist lowers again`() {
        val d = RaiseDetector(tuning)
        var t = 0L
        while (t < 3000) {
            d.onSample(sample(t, 0.05f))
            t += 60
        }
        var first = false
        while (t < 4000) {
            if (d.onSample(sample(t, 0.7f)).arm) first = true
            t += 60
        }
        assertTrue(first)
        // Still raised: another arm decision must not fire even as
        // time passes.
        var second = false
        while (t < 5000) {
            if (d.onSample(sample(t, 0.75f)).arm) second = true
            t += 60
        }
        assertFalse(second)
        // Lower again for minDownMs.
        while (t < 7000) {
            d.onSample(sample(t, 0.05f))
            t += 60
        }
        // Raise again: arms.
        var third = false
        while (t < 8000) {
            if (d.onSample(sample(t, 0.7f)).arm) third = true
            t += 60
        }
        assertTrue(third)
    }

    @Test
    fun `screen interactive still arms, recall first`() {
        val d = RaiseDetector(tuning)
        var t = 0L
        while (t < 3000) {
            d.onSample(sample(t, 0.05f))
            t += 60
        }
        var blocked = false
        while (t < 4000) {
            val dec = d.onSample(sample(t, 0.7f, screen = true))
            if (dec.arm) blocked = true
            t += 60
        }
        assertTrue(blocked)
    }

    @Test
    fun `offbody gate blocks`() {
        val d = RaiseDetector(tuning)
        var t = 0L
        while (t < 3000) {
            d.onSample(sample(t, 0.05f, onBody = true))
            t += 60
        }
        var blocked = false
        while (t < 4000) {
            val dec = d.onSample(sample(t, 0.7f, onBody = false))
            if (dec.blocked) {
                blocked = true
                assertEquals("offbody", dec.gateReason)
            }
            t += 60
        }
        assertTrue(blocked)
    }

    @Test
    fun `recording gate wins over mic gate`() {
        val d = RaiseDetector(tuning)
        var t = 0L
        while (t < 3000) {
            d.onSample(sample(t, 0.05f))
            t += 60
        }
        var last = DetectorDecision()
        while (t < 4000) {
            val dec = d.onSample(sample(t, 0.7f, recording = true, mic = false))
            if (dec.arm || dec.blocked) last = dec
            t += 60
        }
        assertTrue(last.blocked)
        assertEquals("recording", last.gateReason)
    }

    @Test
    fun `raise then quick lower then raise inside hold window does not double fire`() {
        val d = RaiseDetector(tuning)
        var t = 0L
        while (t < 3000) {
            d.onSample(sample(t, 0.05f))
            t += 60
        }
        // Brief flicker up (under raiseHoldMs), back down (under
        // minDownMs), up again and held: arms exactly once, on the
        // held raise.
        t = 3000
        var arms = 0
        d.onSample(sample(t, 0.7f)); t += 120
        d.onSample(sample(t, 0.05f)); t += 300
        while (t < 4500) {
            if (d.onSample(sample(t, 0.7f)).arm) arms++
            t += 60
        }
        assertEquals(1, arms)
    }

    @Test
    fun `dnd gate blocks`() {
        val d = RaiseDetector(tuning)
        var t = 0L
        while (t < 3000) {
            d.onSample(sample(t, 0.05f))
            t += 60
        }
        var last = DetectorDecision()
        while (t < 4000) {
            val dec = d.onSample(sample(t, 0.7f, dnd = true))
            if (dec.arm || dec.blocked) last = dec
            t += 60
        }
        assertTrue(last.blocked)
        assertEquals("dnd", last.gateReason)
    }
}
