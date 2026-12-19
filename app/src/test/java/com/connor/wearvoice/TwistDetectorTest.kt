package com.connor.wearvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * The twist detector's regression surface, driven entirely by
 * synthetic traces: a clean twist toggles exactly once, the return
 * half of the same motion cannot re-toggle, raise-shaped motion and
 * walking oscillation never toggle, and a twist while a recording
 * runs still toggles (a stop never needs the microphone).
 */
class TwistDetectorTest {

    private val tuning = TuningPrefs.DEFAULTS

    private fun sample(
        tMs: Long,
        wx: Float = 0f, wy: Float = 0f, wz: Float = 0f,
        gravY: Float = 0f, gravZ: Float = -9.81f,
        recording: Boolean = false,
        mic: Boolean = true,
        onBody: Boolean = true,
    ) = TwistSample(
        tMs = tMs, wx = wx, wy = wy, wz = wz,
        gravX = 0f, gravY = gravY, gravZ = gravZ,
        onBody = onBody, micAvailable = mic, recording = recording,
    )

    /**
     * One clean twist about the x axis (the forearm axis in this
     * synthetic rig): a constant-speed stroke that sweeps the gravity
     * vector through the y-z plane (the watch face turning), then a
     * settle. Returns all decisions so tests can assert on the whole
     * trace, not just the last sample.
     */
    private fun feedTwist(
        det: TwistDetector,
        startMs: Long,
        sign: Float = 1f,
        peak: Float = 7f,
        strokeMs: Long = 250L,
        settleMs: Long = 300L,
        recording: Boolean = false,
        mic: Boolean = true,
    ): List<TwistDecision> {
        val decisions = mutableListOf<TwistDecision>()
        val step = 20L
        val totalAngle = peak * strokeMs / 1000f
        var t = startMs
        var elapsed = 0L
        while (elapsed < strokeMs) {
            val frac = elapsed.toFloat() / strokeMs
            val faceRad = totalAngle * frac // gravity sweep, same axis
            decisions += det.onSample(
                sample(
                    t,
                    wx = sign * peak,
                    gravY = 9.81f * sin(faceRad),
                    gravZ = -9.81f * cos(faceRad),
                    recording = recording, mic = mic,
                )
            )
            elapsed += step
            t += step
        }
        // Settle: hold still long enough for the settle hold.
        var settled = 0L
        while (settled < settleMs + step) {
            decisions += det.onSample(
                sample(t, recording = recording, mic = mic)
            )
            settled += step
            t += step
        }
        return decisions
    }

    private fun List<TwistDecision>.toggles(): Int = count { it.toggle }
    private fun List<TwistDecision>.theToggle(): TwistDecision = first { it.toggle }

    @Test
    fun `a clean twist toggles exactly once`() {
        val det = TwistDetector(tuning)
        val decisions = feedTwist(det, startMs = 0L)
        assertEquals(1, decisions.toggles())
        val d = decisions.theToggle()
        assertEquals("peak gyro", 7f, d.peakGyro, 0.5f)
        assertTrue("angle ${d.angleDeg}", d.angleDeg in 60f..110f)
        assertTrue("duration ${d.durationMs}", d.durationMs in 200..600)
        assertEquals(TwistDecision.Phase.REFRACTORY, d.phase)
    }

    @Test
    fun `the return half of the same twist cannot re-toggle`() {
        val det = TwistDetector(tuning)
        feedTwist(det, startMs = 0L)
        // The physical return: an opposite-direction twist 400 ms
        // after the first fired, well inside the refractory window.
        val returnTwist = feedTwist(det, startMs = 400L, sign = -1f)
        assertEquals(0, returnTwist.toggles())
        assertTrue(returnTwist.all { !it.blocked })
    }

    @Test
    fun `a second deliberate twist after the refractory toggles again`() {
        val det = TwistDetector(tuning)
        feedTwist(det, startMs = 0L) // fires ~330 ms in
        feedTwist(det, startMs = 400L, sign = -1f) // return, absorbed
        // The stopping twist: same gesture as the first, after the
        // refractory has fully passed.
        val stop = feedTwist(det, startMs = 2500L)
        assertEquals(1, stop.toggles())
    }

    @Test
    fun `a raise never toggles in twist mode`() {
        val det = TwistDetector(tuning)
        // Raise signature: the gravity tilt changes slowly, and what
        // little gyro there is turns about the vertical (parallel to
        // gravity), not about the forearm axis.
        val decisions = mutableListOf<TwistDecision>()
        var t = 0L
        while (t < 3000) {
            val gzNorm = if (t < 1000) 0.05f else 0.05f + (t - 1000) / 500f * 0.73f
            val gz = (gzNorm * 9.81f)
            val gy = kotlin.math.sqrt((9.81f * 9.81f - gz * gz).coerceAtLeast(0f))
            decisions += det.onSample(
                sample(t, wz = 0.5f, gravY = gy, gravZ = gz)
            )
            t += 60
        }
        assertEquals(0, decisions.toggles())
    }

    @Test
    fun `walking-like oscillation never toggles`() {
        val det = TwistDetector(tuning)
        // Arm swing while walking: rotation about the vertical axis,
        // fast enough to pass the speed threshold, wrong axis.
        val decisions = mutableListOf<TwistDecision>()
        var t = 0L
        while (t < 3000) {
            val wz = 4f * sin(2.0 * PI * t / 1000.0).toFloat()
            decisions += det.onSample(sample(t, wz = wz))
            t += 20
        }
        assertEquals(0, decisions.toggles())
    }

    @Test
    fun `a wrist wobble under the angle threshold never toggles`() {
        val det = TwistDetector(tuning)
        // Pronation wobble about the forearm axis: right axis, right
        // speed, but only ~25 degrees each way; the reversal has to
        // pass through a slow point, which aborts the candidate.
        val decisions = mutableListOf<TwistDecision>()
        val omega = 3.9 // rad/s peak: 25 deg at 0.7 Hz about x
        var t = 0L
        while (t < 3000) {
            val face = 0.4363 * sin(2.0 * PI * t / 700.0)
            val wx = (omega * cos(2.0 * PI * t / 700.0)).toFloat()
            decisions += det.onSample(
                sample(
                    t, wx = wx,
                    gravY = 9.81f * sin(face).toFloat(),
                    gravZ = -9.81f * cos(face).toFloat(),
                )
            )
            t += 20
        }
        assertEquals(0, decisions.toggles())
        assertTrue("wobbles abort as candidates", decisions.any { it.aborted })
    }

    @Test
    fun `a twist while recording toggles without a microphone`() {
        // The stop half of the toggle must survive a dead mic claim:
        // ending a take never needs the microphone.
        val det = TwistDetector(tuning)
        val decisions = feedTwist(det, startMs = 0L, recording = true, mic = false)
        assertEquals(1, decisions.toggles())
        assertEquals(0, decisions.count { it.blocked })
    }

    @Test
    fun `an idle twist without mic or wrist blocks instead of toggling`() {
        val det = TwistDetector(tuning)
        val decisions = feedTwist(det, startMs = 0L, mic = false)
        assertEquals(0, decisions.toggles())
        assertEquals(1, decisions.count { it.blocked })
        assertEquals("mic_unavailable", decisions.first { it.blocked }.gateReason)
    }

    @Test
    fun `a trace clock starting at zero works`() {
        // The sentinel rule: hold windows use -1, never 0, so a trace
        // that legitimately starts at t=0 must still complete.
        val det = TwistDetector(tuning)
        val decisions = feedTwist(det, startMs = 0L)
        assertEquals(1, decisions.toggles())
    }

    @Test
    fun `angle below the threshold does not toggle`() {
        val det = TwistDetector(tuning)
        // 40 degrees: 3 rad/s for 230 ms. Under the 60 degree default.
        val decisions = feedTwist(det, startMs = 0L, peak = 3f, strokeMs = 230L)
        assertEquals(0, decisions.toggles())
    }
}

/**
 * The twist take-end contract: noise takes are discarded, discards
 * always win, and a take with real speech sends on any stop reason.
 */
class TwistTakePolicyTest {
    private val policy = TwistTakePolicy(minSpeechMs = 250L)

    @Test
    fun `a take with no speech discards`() {
        assertFalse(policy.shouldSend(totalSpeechMs = 0L, discardRequested = false))
        assertFalse(policy.shouldSend(totalSpeechMs = 100L, discardRequested = false))
    }

    @Test
    fun `a take with real speech sends`() {
        assertTrue(policy.shouldSend(totalSpeechMs = 250L, discardRequested = false))
        assertTrue(policy.shouldSend(totalSpeechMs = 8000L, discardRequested = false))
    }

    @Test
    fun `a settings hold discards regardless of speech`() {
        assertFalse(policy.shouldSend(totalSpeechMs = 9000L, discardRequested = true))
    }
}
