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

    // ---- captured-sequence regressions (2026-12-19 wear test, v19) ----
    // The watch stuck with every raise gated as "recording" and arms
    // frozen after an auto_stop: lowered events kept arriving but
    // nothing re-armed until force-stop. These pin the contract each
    // of the three captured sequences needs: a lowered period always
    // re-arms eligibility once the recording flag is clear.

    /** One held lowered period, then the held raise's completion decision. */
    private fun RaiseDetector.cycle(t0: Long, recording: Boolean): DetectorDecision {
        var t = t0
        while (t < t0 + 1200) {
            onSample(sample(t, 0.05f, recording = recording))
            t += 60
        }
        var decided = DetectorDecision()
        while (t < t0 + 3000 &&
            !decided.arm && !decided.blocked && !decided.raiseWithoutDown
        ) {
            decided = onSample(sample(t, 0.7f, recording = recording))
            t += 60
        }
        return decided
    }

    @Test
    fun `arm then take then auto_stop then lowered arms the next raise`() {
        // The captured 15:51 sequence: arm, speech confirm (take
        // live, recording flag true), auto_stop (flag false), two
        // lowered events that kept failing to re-arm, no arm after.
        val d = RaiseDetector(tuning)
        val armDec = d.cycle(0, recording = false)
        assertTrue("first raise did not arm", armDec.arm)

        // The take is live: raises mid-take block, as before.
        val midTake = d.cycle(3000, recording = true)
        assertTrue(midTake.blocked)
        assertEquals("recording", midTake.gateReason)

        // auto_stop finished the take (recordingActive cleared) and
        // the wrist comes down: the very next raise MUST arm.
        val after = d.cycle(6000, recording = false)
        assertTrue(
            "raise after auto_stop + lowered did not arm (the v19 stuck state)",
            after.arm,
        )
    }

    @Test
    fun `discard then lowered arms the next raise`() {
        // The settings-hold discard path: same contract as auto_stop.
        val d = RaiseDetector(tuning)
        assertTrue(d.cycle(0, recording = false).arm)
        val discarded = d.cycle(3000, recording = true)
        assertTrue(discarded.blocked)
        val after = d.cycle(6000, recording = false)
        assertTrue("raise after discard + lowered did not arm", after.arm)
    }

    @Test
    fun `service restart mid-raised then lowered then raise arms`() {
        // A restart (update, sticky restart, tuning reload) replaces
        // the detector while the arm is up: the first raise on the
        // fresh detector is raise_without_down, one lowered period
        // re-arms, and the next raise arms again.
        val fresh = RaiseDetector(tuning)
        var t = 0L
        var rwd = 0
        var armed = false
        while (t < 2000) {
            val dec = fresh.onSample(sample(t, 0.8f, recording = false))
            if (dec.raiseWithoutDown) rwd++
            if (dec.arm) armed = true
            t += 60
        }
        assertEquals(1, rwd)
        assertFalse(armed)
        // Lowered, then a raise: must arm, not stay frozen.
        val after = fresh.cycle(2000, recording = false)
        assertTrue("raise after restart + lowered did not arm", after.arm)
    }

    @Test
    fun `stuck recording flag never arms across repeated raise cycles`() {
        // What the watch did for the whole stuck window: with the
        // recording flag welded true, every gesture must block, arms
        // must stay frozen, and sawDown must still track the lowered
        // periods (visible in the export via the new fields).
        val d = RaiseDetector(tuning)
        assertTrue(d.cycle(0, recording = false).arm)
        var t = 3000L
        repeat(5) { i ->
            val dec = d.cycle(t, recording = true)
            assertTrue("cycle $i armed with the recording flag up", dec.blocked)
            assertEquals("recording", dec.gateReason)
            assertFalse("sawDown was consumed with no re-arm", dec.sawDown)
            t += 3000
        }
    }

    @Test
    fun `sawDown tracks eligibility on every decision`() {
        val d = RaiseDetector(tuning)
        var t = 0L
        val before = d.onSample(sample(t, 0.8f))
        assertFalse("raised with no lowered period", before.sawDown)
        while (t < 1200) {
            val dec = d.onSample(sample(t, 0.05f))
            t += 60
            if (dec.phase == DetectorDecision.Phase.DOWN) {
                assertTrue("held-down decision lost sawDown", dec.sawDown)
            }
        }
        var after = DetectorDecision()
        while (t < 3000 && !after.arm && !after.blocked) {
            after = d.onSample(sample(t, 0.7f))
            t += 60
        }
        assertTrue(after.arm || after.blocked)
    }

    @Test
    fun `trace clock starting at zero still arms after a lowered period`() {
        // The sentinel-learning regression: t=0 is a legal trace
        // clock, and a 0 sentinel would re-anchor the down window on
        // every sample so minDownMs never elapsed.
        val d = RaiseDetector(tuning)
        var t = 0L
        while (t < 1200) {
            d.onSample(sample(t, 0.05f))
            t += 60
        }
        var armed = false
        while (t < 3000) {
            if (d.onSample(sample(t, 0.7f)).arm) armed = true
            t += 60
        }
        assertTrue("t=0 clock never satisfied minDownMs", armed)
    }
}
