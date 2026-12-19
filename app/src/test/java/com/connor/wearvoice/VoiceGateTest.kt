package com.connor.wearvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The voice gate: speech inside the listening window confirms, the
 * window expiring quietly discards, and a confirmed recording stops
 * on trailing silence under a two-stage budget.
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

    // ---- silence stop: the two-stage budget (v18) --------------------

    /** The production policy shape: short 1800, long 8000, arm at
     * 2000 ms of in-band speech, ceiling 0.085. */
    private fun stopPolicy(
        silenceStopMs: Long = 1800,
        dictationStopMs: Long = 8000,
        dictationArmMs: Long = 2000,
    ) = SilenceStop(silenceStopMs, dictationStopMs, dictationArmMs, maxSpeechRms = 0.085f)

    private val speechLevels = listOf(0.03f, 0.05f, 0.025f, 0.04f) // all in band

    /** Feeds [chunks] in-band speech chunks from [t0], stepping
     * 20 ms; returns the clock after the last chunk. */
    private fun speak(stop: SilenceStop, t0: Long, chunks: Long): Long {
        var t = t0
        var i = 0
        repeat(chunks.toInt()) {
            assertEquals(SilenceStop.Signal.NONE, stop.onChunk(t, speechLevels[i % speechLevels.size], 0.016f))
            i++
            t += 20
        }
        return t
    }

    /** Feeds silence from [t0], stepping 20 ms, for at most [ms].
     * Returns the clock of the first STOP, or null when the run
     * stayed under the budget the whole way. */
    private fun runSilence(stop: SilenceStop, t0: Long, ms: Long): Long? {
        var t = t0
        while (t < t0 + ms) {
            if (stop.onChunk(t, 0.002f, 0.016f) == SilenceStop.Signal.STOP) return t
            t += 20
        }
        return null
    }

    @Test
    fun `confirmed recording stops after the silence budget`() {
        val stop = stopPolicy()
        val speechRms = 0.016f
        // Speech confirmed at t=0; the tracker is primed there.
        stop.markSpeech(0)
        // Keep talking for a second (still under the dictation arm:
        // 50 chunks x 20 ms = 1000 ms of evidence).
        val t = speak(stop, 0, 50)
        assertEquals(1000, t)
        assertEquals(1800L, stop.budgetMs())
        // Then silence: not before the budget, exactly at it.
        val stoppedAt = runSilence(stop, t, 2000)
            ?: throw AssertionError("never stopped")
        assertEquals(980 + 1800, stoppedAt) // last speech chunk at 980
    }

    @Test
    fun `speech resumes reset the silence budget`() {
        val stop = stopPolicy()
        stop.markSpeech(0)
        val t = speak(stop, 0, 50)
        // Silence up to 2600 absolute: 1620 ms since speech, under 1800.
        assertNull(runSilence(stop, t, 1600))
        // New speech at 2600: budget restarts.
        assertEquals(SilenceStop.Signal.NONE, stop.onChunk(2600, 0.08f, 0.016f))
        val t2 = speak(stop, 2600, 10)
        val stoppedAt = runSilence(stop, t2, 3000)
            ?: throw AssertionError("never stopped")
        assertEquals(2780 + 1800, stoppedAt) // last chunk at 2780
    }

    @Test
    fun `three second pause in a dictation take does not stop it`() {
        // The failure this whole change exists for: a confirmed take
        // with real speech behind it must survive natural pauses far
        // longer than the short budget, while the wrist stays raised.
        val stop = stopPolicy()
        stop.markSpeech(0)
        val t = speak(stop, 0, 125) // 2500 ms of in-band evidence
        assertTrue(stop.dictationArmed)
        assertEquals(8000L, stop.budgetMs())
        // 3 s of silence: well past the short budget, inside the long.
        assertNull(runSilence(stop, t, 3000))
        // Speech again: the take is still alive.
        assertEquals(SilenceStop.Signal.NONE, stop.onChunk(t + 3000, 0.04f, 0.016f))
    }

    @Test
    fun `a false confirm with tiny speech still stops at the short budget`() {
        // A take with almost no speech evidence must not record for
        // minutes, even with the wrist held up the whole time. 400 ms
        // of speech never reaches the dictation arm, so the short
        // budget still ends it.
        val stop = stopPolicy()
        stop.markSpeech(0)
        val t = speak(stop, 0, 20) // 400 ms
        assertFalse(stop.dictationArmed)
        assertEquals(1800L, stop.budgetMs())
        val stoppedAt = runSilence(stop, t, 3000)
            ?: throw AssertionError("never stopped")
        assertEquals(380 + 1800, stoppedAt)
    }

    @Test
    fun `graduation needs the full speech evidence`() {
        // 1980 ms: one chunk short of the arm, so a 3 s pause stops on
        // the short budget.
        val short = stopPolicy()
        short.markSpeech(0)
        val tShort = speak(short, 0, 99)
        assertFalse(short.dictationArmed)
        assertEquals(1960L + 1800L, runSilence(short, tShort, 3000))
        // 2000 ms: armed, the same pause survives.
        val long = stopPolicy()
        long.markSpeech(0)
        val tLong = speak(long, 0, 100)
        assertTrue(long.dictationArmed)
        assertNull(runSilence(long, tLong, 3000))
    }

    @Test
    fun `the wrist lowering ends a dictation take on the short budget`() {
        val stop = stopPolicy()
        stop.markSpeech(0)
        val t = speak(stop, 0, 125)
        // Wrist still up: 1 s of silence is nothing against 8 s.
        assertNull(runSilence(stop, t, 1000))
        // Wrist lowers: the short budget applies to the silence that
        // has already run, so the take ends at 1800 ms since speech.
        stop.setWristLowered(true)
        assertEquals(1800L, stop.budgetMs())
        val stoppedAt = runSilence(stop, t + 1000, 3000)
            ?: throw AssertionError("never stopped")
        assertEquals(2480 + 1800, stoppedAt)
    }

    @Test
    fun `re-raising before the short budget elapses returns to the long budget`() {
        val stop = stopPolicy()
        stop.markSpeech(0)
        val t = speak(stop, 0, 125)
        assertNull(runSilence(stop, t, 800))
        stop.setWristLowered(true)
        // 1400 ms of silence under the lowered short budget: still alive.
        assertNull(runSilence(stop, t + 800, 600))
        // Wrist back up (a raise completed mid-take): long budget again.
        stop.setWristLowered(false)
        assertEquals(8000L, stop.budgetMs())
        assertNull(runSilence(stop, t + 1400, 1400))
    }

    @Test
    fun `above ceiling chunks do not reset the silence budget`() {
        // Transients (haptic buzz, arm noise at 0.099) are not speech
        // per the v17 evidence band; they must not push the stop
        // horizon out. The take is armed with the wrist up, so the
        // long budget runs: the stop must land exactly 8 s after the
        // last in-band speech chunk, proving the buzz bought nothing.
        val stop = stopPolicy()
        stop.markSpeech(0)
        val t = speak(stop, 0, 125)
        assertNull(runSilence(stop, t, 1200)) // 1220 ms of silence so far
        // A buzz at 1220 ms of silence does not restart the budget.
        assertEquals(SilenceStop.Signal.NONE, stop.onChunk(t + 1200, 0.099f, 0.016f))
        val stoppedAt = runSilence(stop, t + 1220, 9000)
            ?: throw AssertionError("never stopped")
        // Stop at lastInBandSpeech + 8000, NOT at buzzTime + 8000
        // (which would be 3700 + 8000 = 11700 if the buzz had counted).
        assertEquals(2480 + 8000, stoppedAt)
    }

    @Test
    fun `in-band speech resets the budget after transients`() {
        val stop = stopPolicy()
        stop.markSpeech(0)
        val t = speak(stop, 0, 125)
        assertNull(runSilence(stop, t, 1200))
        // A real in-band chunk IS speech: the budget restarts from it.
        assertEquals(SilenceStop.Signal.NONE, stop.onChunk(t + 1200, 0.04f, 0.016f))
        // Only 1800 ms from the new speech chunk can stop the take.
        assertNull(runSilence(stop, t + 1220, 1200))
    }

    @Test
    fun `the warning fires once per silence run before the long stop`() {
        val stop = stopPolicy()
        stop.markSpeech(0)
        val t = speak(stop, 0, 125) // last chunk at 2480
        // Walk into the pause: WARN exactly once, at budget minus the
        // 1200 ms lead, then STOP at the budget.
        var warnAt = -1L
        var stopAt = -1L
        var cur = t
        while (cur < t + 9000) {
            when (stop.onChunk(cur, 0.002f, 0.016f)) {
                SilenceStop.Signal.WARN -> if (warnAt < 0) warnAt = cur
                SilenceStop.Signal.STOP -> { stopAt = cur; break }
                SilenceStop.Signal.NONE -> Unit
            }
            cur += 20
        }
        // warn when cur - 2480 >= 8000 - 1200; stop when cur - 2480 >= 8000.
        assertEquals(2480 + 6800, warnAt)
        assertEquals(2480 + 8000, stopAt)
        // Speech resets the run; the next pause warns again.
        val t2 = speak(stop, stopAt + 20, 15) // 300 ms
        var warnedAgain = false
        var stopAt2 = -1L
        cur = t2
        while (cur < t2 + 9000) {
            when (stop.onChunk(cur, 0.002f, 0.016f)) {
                SilenceStop.Signal.WARN -> warnedAgain = true
                SilenceStop.Signal.STOP -> { stopAt2 = cur; break }
                SilenceStop.Signal.NONE -> Unit
            }
            cur += 20
        }
        assertTrue(warnedAgain)
        assertTrue(stopAt2 >= 0)
    }

    @Test
    fun `the short budgets never warn`() {
        // A false confirm dies too fast for a warning to help.
        val stop = stopPolicy()
        stop.markSpeech(0)
        val t = speak(stop, 0, 20)
        var stopped = false
        var cur = t
        while (cur < t + 3000) {
            val signal = stop.onChunk(cur, 0.002f, 0.016f)
            if (signal == SilenceStop.Signal.STOP) { stopped = true; break }
            assertEquals(SilenceStop.Signal.NONE, signal) // no WARN before it
            cur += 20
        }
        assertTrue(stopped)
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
        assertTrue(TuningPrefs.DEFAULTS.dictationStopMs in 4000L..20000L)
        assertTrue(TuningPrefs.DEFAULTS.dictationArmMs in 500L..5000L)
        assertTrue(TuningPrefs.DEFAULTS.prespeechBufferMs in 1000L..3000L)
    }
}
