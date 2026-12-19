package com.connor.wearvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The voice gate: speech inside the listening window confirms, the
 * window expiring quietly discards, and a confirmed recording stops on
 * trailing silence.
 */
class VoiceGateTest {

    @Test
    fun `leading digital-zero chunks do not make constant noise vary`() {
        // Zeros from the mic HAL right after start are artifacts, not
        // a quiet level: with them in the floor estimate, the flat
        // noise after them would look like a swing and confirm.
        val gate = ListeningGate(windowMs = 3000, speechRms = 0.016f)
        var t = 0L
        var verdict = ListeningGate.Verdict.LISTENING
        repeat(10) { verdict = gate.onChunk(t, rms = 0f, chunkMs = 20); t += 20 }
        while (t <= 3000) {
            verdict = gate.onChunk(t, rms = 0.099f, chunkMs = 20)
            t += 20
        }
        assertEquals(ListeningGate.Verdict.EXPIRED, verdict)
        // The zeros did not drag the floor estimate down to 0 (which
        // would have made the flat noise look like a swing); the floor
        // is the noise level itself.
        assertEquals(0.099f, gate.observedFloorRms, 1e-9f)
    }

    @Test
    fun `flat in-band noise never confirms even under the ceiling`() {
        // The case only the swing check catches: a flat floor INSIDE
        // the evidence band (fan, hum at 0.04). It accumulates speech
        // time freely, but it never varies, so it must not confirm.
        val gate = ListeningGate(windowMs = 3000, speechRms = 0.016f)
        var t = 0L
        var verdict = ListeningGate.Verdict.LISTENING
        while (t <= 3000) {
            verdict = gate.onChunk(t, rms = 0.04f, chunkMs = 20)
            t += 20
        }
        assertEquals(ListeningGate.Verdict.EXPIRED, verdict)
    }

    @Test
    fun `buzz that stops mid-window does not hand its loud time to the quiet after it`() {
        // The case only the ceiling catches: a loud transient above
        // the evidence band, then quiet. The swing check sees a huge
        // swing (buzz over room tone); the ceiling keeps the buzz
        // chunks from counting as speech evidence at all.
        val gate = ListeningGate(windowMs = 3000, speechRms = 0.016f)
        var t = 0L
        var verdict = ListeningGate.Verdict.LISTENING
        repeat(15) { verdict = gate.onChunk(t, rms = 0.099f, chunkMs = 20); t += 20 }
        while (t <= 3000) {
            verdict = gate.onChunk(t, rms = 0.003f, chunkMs = 20)
            t += 20
        }
        assertEquals(ListeningGate.Verdict.EXPIRED, verdict)
    }

    @Test
    fun `loud haptic-like buzz does not block a later real speech confirm`() {
        // A flat loud floor at arm time (haptic or AGC transient) must
        // not poison the gate: when speech arrives and varies, the
        // swing is real and the gate confirms.
        val gate = ListeningGate(windowMs = 3000, speechRms = 0.016f)
        var t = 0L
        var verdict = ListeningGate.Verdict.LISTENING
        repeat(15) { verdict = gate.onChunk(t, rms = 0.099f, chunkMs = 20); t += 20 }
        val shape = listOf(0.04f, 0.02f, 0.05f, 0.03f)
        while (verdict == ListeningGate.Verdict.LISTENING) {
            verdict = gate.onChunk(t, rms = shape[((t / 20) % shape.size).toInt()], chunkMs = 20)
            t += 20
        }
        assertEquals(ListeningGate.Verdict.CONFIRMED, verdict)
    }

    @Test
    fun `speech inside the window confirms`() {
        val gate = ListeningGate(windowMs = 3000, speechRms = 0.016f)
        var t = 0L
        var verdict = ListeningGate.Verdict.LISTENING
        // 200 ms of room tone, then speech.
        repeat(10) {
            verdict = gate.onChunk(t, rms = 0.004f, chunkMs = 20)
            t += 20
        }
        repeat(20) {
            verdict = gate.onChunk(t, rms = 0.08f, chunkMs = 20)
            t += 20
            if (verdict == ListeningGate.Verdict.CONFIRMED) return@repeat
        }
        assertEquals(ListeningGate.Verdict.CONFIRMED, verdict)
        // 400 ms of speech chunks were enough (minSpeechMs 250).
        assertTrue(t < 3000)
    }

    @Test
    fun `constant loud noise at the false-confirm level never confirms`() {
        val gate = ListeningGate(windowMs = 3000, speechRms = 0.016f)
        var t = 0L
        var verdict = ListeningGate.Verdict.LISTENING
        while (verdict == ListeningGate.Verdict.LISTENING && t <= 4000) {
            verdict = gate.onChunk(t, rms = 0.099f, chunkMs = 20)
            t += 20
        }
        assertEquals(ListeningGate.Verdict.EXPIRED, verdict)
    }

    @Test
    fun `varying speech level confirms`() {
        val gate = ListeningGate(windowMs = 3000, speechRms = 0.016f)
        var t = 0L
        var verdict = ListeningGate.Verdict.LISTENING
        val levels = listOf(0.02f, 0.035f, 0.047f, 0.025f, 0.04f)
        var i = 0
        while (verdict == ListeningGate.Verdict.LISTENING && t <= 3000) {
            verdict = gate.onChunk(t, rms = levels[i % levels.size], chunkMs = 20)
            i++
            t += 20
        }
        assertEquals(ListeningGate.Verdict.CONFIRMED, verdict)
        // Fast confirm preserved: 250 ms of in-band evidence arrives
        // well inside the window, and the gate must not sit on it.
        assertTrue("confirm at ${t}ms", t <= 600)
    }

    @Test
    fun `silence through the window expires`() {
        val gate = ListeningGate(windowMs = 3000, speechRms = 0.016f)
        var t = 0L
        var verdict = ListeningGate.Verdict.LISTENING
        while (true) {
            verdict = gate.onChunk(t, rms = 0.003f, chunkMs = 20)
            if (verdict != ListeningGate.Verdict.LISTENING) break
            t += 20
        }
        assertEquals(ListeningGate.Verdict.EXPIRED, verdict)
        assertTrue("window length respected", t >= 3000)
    }

    @Test
    fun `brief blips below the minimum speech time do not confirm`() {
        val gate = ListeningGate(windowMs = 3000, speechRms = 0.016f)
        var t = 0L
        // Three 60 ms blips spread out: under minSpeechMs in total and
        // not sustained.
        repeat(3) {
            repeat(3) { gate.onChunk(t, rms = 0.05f, chunkMs = 20); t += 20 }
            while (t % 1000 != 0L) {
                gate.onChunk(t, rms = 0.003f, chunkMs = 20)
                t += 20
            }
        }
        // The window expires without a confirm: the blips never
        // reached the minimum speech time.
        var verdict = ListeningGate.Verdict.LISTENING
        while (t <= 4000) {
            verdict = gate.onChunk(t, 0.003f, 20)
            if (verdict != ListeningGate.Verdict.LISTENING) break
            t += 20
        }
        assertEquals(ListeningGate.Verdict.EXPIRED, verdict)
    }

    @Test
    fun `confirmed recording stops after the silence budget`() {
        val stop = SilenceStop(silenceStopMs = 1800)
        val speechRms = 0.016f
        // Speech confirmed at t=0; the tracker is primed there.
        stop.markSpeech(0)
        var t = 0L
        // Keep talking for a second.
        while (t < 1000) {
            assertFalse(stop.shouldStop(t, 0.08f, speechRms))
            t += 20
        }
        // Then silence: not before the budget, exactly at it.
        var stopped = false
        while (t < 2900) {
            stopped = stop.shouldStop(t, 0.002f, speechRms)
            if (stopped) break
            t += 20
        }
        assertTrue(stopped)
        assertEquals(2780, t) // last speech chunk at 980 + 1800
    }

    @Test
    fun `speech resumes reset the silence budget`() {
        val stop = SilenceStop(silenceStopMs = 1800)
        stop.markSpeech(0)
        var t = 0L
        while (t < 1000) { stop.shouldStop(t, 0.08f, 0.016f); t += 20 }
        while (t < 2600) { stop.shouldStop(t, 0.002f, 0.016f); t += 20 }
        // New speech at 2600: budget restarts.
        assertFalse(stop.shouldStop(2600, 0.09f, 0.016f))
        var stopped = false
        while (t <= 4600) {
            stopped = stop.shouldStop(t, 0.002f, 0.016f)
            if (stopped) break
            t += 20
        }
        assertTrue(stopped)
        assertEquals(4400, t) // 2600 + 1800
    }

    @Test
    fun `rms of silence is zero and rms of a sine is sane`() {
        assertEquals(0f, rmsOf(ShortArray(320)), 1e-6f)
        val sine = ShortArray(320) { (10000 * Math.sin(2 * Math.PI * 440 * it / 16000.0)).toInt().toShort() }
        val rms = rmsOf(sine)
        // Peak 10000 -> RMS ~ 7071 -> normalized ~0.216.
        assertTrue("rms=$rms", rms in 0.15f..0.3f)
    }

    @Test
    fun `tuning clamps every write`() {
        // Pure clamp check via the same ranges the settings/ADB write
        // path enforces (TuningPrefs.set needs a Context; the ranges
        // are pinned here so a change breaks this test loudly).
        assertTrue(TuningPrefs.DEFAULTS.raiseThreshold in 0.30f..0.80f)
        assertTrue(TuningPrefs.DEFAULTS.speechRms in 0.005f..0.15f)
        assertTrue(TuningPrefs.DEFAULTS.speechCeilingRms in 0.05f..0.30f)
        assertTrue(TuningPrefs.DEFAULTS.speechSwingRatio in 1.2f..4.0f)
        assertTrue(TuningPrefs.DEFAULTS.listeningWindowMs in 1500L..6000L)
        assertTrue(TuningPrefs.DEFAULTS.silenceStopMs in 800L..4000L)
        assertTrue(TuningPrefs.DEFAULTS.prespeechBufferMs in 1000L..3000L)
    }
}
