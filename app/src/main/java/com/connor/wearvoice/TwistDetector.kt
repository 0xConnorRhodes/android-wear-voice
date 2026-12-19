package com.connor.wearvoice

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The wrist twist detector: a pure state machine over per-sample gyro
 * and gravity readings. Like RaiseDetector it knows nothing about
 * Android plumbing; the service feeds it [TwistSample]s and acts on
 * [TwistDecision]s. Every knob comes from TuningPrefs.Tuning so
 * tuning iterations are data changes, not code changes.
 *
 * The gesture (from Connor's 2026-12-19 video): the forearm twists
 * around its own long axis, rotating the watch face from facing
 * outward/down to facing the wearer. The physical signature:
 * - large angular velocity about ONE axis that stays roughly
 *   perpendicular to gravity (the forearm axis is horizontal while
 *   the arm is out, and the gravity vector rotates in the plane
 *   perpendicular to it),
 * - integrated rotation of about twistAngleDeg degrees or more
 *   within twistWindowMs,
 * - then the motion settles.
 *
 * One completed twist toggles: idle starts a recording, recording
 * stops and sends it. Two guards keep one physical twist from
 * counting twice and everyday motion from counting at all:
 * - The angle integration only continues while the motion stays
 *   fast (keepGyro) and about the SAME axis (axisKeepDot). A
 *   reversal, which every oscillation (walking, gesturing) contains,
 *   must pass through a slow point and an axis break, either of
 *   which aborts the candidate; the accumulated angle never survives
 *   a direction flip.
 * - After a toggle the detector sits in a refractory window
 *   (refractoryMs) during which nothing can fire, so the return half
 *   of the same twist, or a bounce, cannot double-toggle.
 *
 * Deliberately NOT a gate: the watch's absolute orientation. The
 * first twist ends with the face pointing at the wearer, and the
 * stopping twist starts exactly from there, so "face must start
 * away" would break the second half of the toggle.
 */
data class TwistSample(
    /** Monotonic sample time, any epoch consistent within one run. */
    val tMs: Long,
    /** Gyroscope in rad/s, device frame. 0 when the sensor is absent. */
    val wx: Float,
    val wy: Float,
    val wz: Float,
    /** Gravity in m/s^2, device frame. */
    val gravX: Float,
    val gravY: Float,
    val gravZ: Float,
    /** Whether the watch reports on-wrist. Absent sensor means true. */
    val onBody: Boolean,
    /** Whether the microphone can actually be opened right now. */
    val micAvailable: Boolean,
    /** Whether a recording is currently running (own or the activity's). */
    val recording: Boolean,
)

/** One detector output per input sample. */
data class TwistDecision(
    /** True exactly once per completed twist, at the settle moment. */
    val toggle: Boolean = false,
    /** True when a twist completed but a gate refused to start a
     * recording (never refuses a stop). */
    val blocked: Boolean = false,
    /** The refusing gate's name, empty when not blocked. */
    val gateReason: String = "",
    /** True when a candidate was discarded mid-stroke (axis break,
     * slow dip, window exceeded). Counter material, not an event
     * storm: the service rate-limits these. */
    val aborted: Boolean = false,
    val abortReason: String = "",
    /** Peak |gyro| seen during the candidate (rad/s). */
    val peakGyro: Float = 0f,
    /** Integrated angle at the decision (degrees, signed along the
     * candidate axis). */
    val angleDeg: Float = 0f,
    /** Candidate duration at the decision (ms). */
    val durationMs: Long = 0L,
    /** Detector phase after this sample, for logs and tests. */
    val phase: Phase = Phase.UNKNOWN,
) {
    enum class Phase { UNKNOWN, IDLE, TWISTING, SETTLING, REFRACTORY }
}

class TwistDetector(private val tuning: TuningPrefs.Tuning) {

    private var phase: TwistDecision.Phase = TwistDecision.Phase.UNKNOWN

    // Candidate state. Unset sentinels are -1: a trace clock may
    // legitimately start at t=0 (the sentinel-learning failure mode).
    private var candidateStartMs = -1L
    private var axisX = 0f
    private var axisY = 0f
    private var axisZ = 0f
    private var angleRad = 0f
    private var peakGyro = 0f
    private var angleReachedMs = -1L
    private var settledSinceMs = -1L

    private var refractoryUntilMs = -1L
    private var lastSampleMs = -1L

    val currentPhase: TwistDecision.Phase get() = phase

    /** Feed one sample, get the decision. Pure: no clocks of its own. */
    fun onSample(s: TwistSample): TwistDecision {
        val dtMs = if (lastSampleMs < 0L || s.tMs <= lastSampleMs) {
            0L
        } else {
            (s.tMs - lastSampleMs).coerceAtMost(100L)
        }
        lastSampleMs = s.tMs

        val mag = sqrt(s.wx * s.wx + s.wy * s.wy + s.wz * s.wz)
        val gNorm = sqrt(s.gravX * s.gravX + s.gravY * s.gravY + s.gravZ * s.gravZ)
        if (gNorm < 0.5f) {
            // Degenerate gravity (free fall, sensor glitch): the axis
            // checks need a direction; hold state, decide nothing.
            return decision(phase)
        }

        if (mag > peakGyro) peakGyro = mag

        if (phase == TwistDecision.Phase.REFRACTORY) {
            if (s.tMs >= refractoryUntilMs) phase = TwistDecision.Phase.IDLE
            else return decision(TwistDecision.Phase.REFRACTORY)
        }

        if (phase == TwistDecision.Phase.UNKNOWN || phase == TwistDecision.Phase.IDLE) {
            phase = TwistDecision.Phase.IDLE
            if (mag < tuning.twistStartGyro) return decision(TwistDecision.Phase.IDLE)
            // The stroke's axis must be roughly perpendicular to
            // gravity: a twist about the horizontal forearm axis
            // rotates gravity in the plane perpendicular to it, while
            // walking's arm swing turns about the vertical (axis
            // parallel to gravity) and never starts.
            if (abs(axisGravityDot(s, gNorm)) > tuning.twistAxisMaxDot) {
                return decision(TwistDecision.Phase.IDLE)
            }
            startCandidate(s.tMs, mag, s.wx / mag, s.wy / mag, s.wz / mag)
            return decision(TwistDecision.Phase.TWISTING)
        }

        if (phase == TwistDecision.Phase.TWISTING) {
            if (s.tMs - candidateStartMs > tuning.twistWindowMs) {
                return abort("window")
            }
            if (mag >= tuning.twistKeepGyro) {
                // Same axis, still: a direction flip has to break this
                // check, a reversal through a slow point breaks the
                // keep check below. Either ends the candidate.
                val wDot = axisDot(s.wx, s.wy, s.wz, mag)
                if (wDot < tuning.twistAxisKeepDot) return abort("axis")
                // Gravity stays perpendicular to the stroke axis; a
                // slacker bound than at start, because the wrist arcs
                // a little while twisting.
                if (abs(axisGravityDot(s, gNorm)) > tuning.twistAxisMaxDot + 0.15f) {
                    return abort("gravity")
                }
                angleRad += wDot * mag * (dtMs / 1000f)
                if (abs(angleRad) >= Math.toRadians(tuning.twistAngleDeg.toDouble()).toFloat()) {
                    phase = TwistDecision.Phase.SETTLING
                    angleReachedMs = s.tMs
                    settledSinceMs = -1L
                }
                return decision(TwistDecision.Phase.TWISTING)
            }
            return abort("dip")
        }

        if (phase == TwistDecision.Phase.SETTLING) {
            // Residual rotation past the threshold still counts, so
            // the reported angle matches the whole stroke.
            if (mag >= tuning.twistKeepGyro) {
                val wDot = axisDot(s.wx, s.wy, s.wz, mag)
                if (wDot >= tuning.twistAxisKeepDot) {
                    angleRad += wDot * mag * (dtMs / 1000f)
                }
            }
            if (mag <= tuning.twistSettleGyro) {
                if (settledSinceMs < 0L) settledSinceMs = s.tMs
                if (s.tMs - settledSinceMs >= tuning.twistSettleHoldMs) {
                    return complete(s)
                }
            } else {
                settledSinceMs = -1L
            }
            if (s.tMs - angleReachedMs > tuning.twistSettleDeadlineMs) {
                // Motion never settled cleanly (a long slow roll).
                // The angle condition already passed; hold the twist
                // rather than swallowing a deliberate gesture.
                return complete(s)
            }
            return decision(TwistDecision.Phase.SETTLING)
        }

        return decision(phase)
    }

    private fun startCandidate(tMs: Long, startMag: Float, nx: Float, ny: Float, nz: Float) {
        phase = TwistDecision.Phase.TWISTING
        candidateStartMs = tMs
        axisX = nx
        axisY = ny
        axisZ = nz
        angleRad = 0f
        // The sample that started the candidate is the first peak
        // datum; resetting to 0 here would drop it.
        peakGyro = startMag
        angleReachedMs = -1L
        settledSinceMs = -1L
    }

    /** Axis unit vector dotted with the normalized gravity vector. */
    private fun axisGravityDot(s: TwistSample, gNorm: Float): Float {
        val gx = s.gravX / gNorm
        val gy = s.gravY / gNorm
        val gz = s.gravZ / gNorm
        return axisX * gx + axisY * gy + axisZ * gz
    }

    /** Current gyro direction dotted with the candidate axis (sign
     * keeps the stroke direction; a reversal goes negative). */
    private fun axisDot(wx: Float, wy: Float, wz: Float, mag: Float): Float =
        (axisX * wx + axisY * wy + axisZ * wz) / mag

    private fun abort(reason: String): TwistDecision {
        val d = TwistDecision(
            aborted = true,
            abortReason = reason,
            peakGyro = peakGyro,
            angleDeg = Math.toDegrees(angleRad.toDouble()).toFloat(),
            durationMs = (lastSampleMs - candidateStartMs).coerceAtLeast(0L),
            phase = TwistDecision.Phase.IDLE,
        )
        phase = TwistDecision.Phase.IDLE
        candidateStartMs = -1L
        return d
    }

    private fun complete(s: TwistSample): TwistDecision {
        phase = TwistDecision.Phase.REFRACTORY
        refractoryUntilMs = s.tMs + tuning.twistRefractoryMs
        val d = TwistDecision(
            peakGyro = peakGyro,
            angleDeg = Math.toDegrees(angleRad.toDouble()).toFloat(),
            durationMs = (s.tMs - candidateStartMs).coerceAtLeast(0L),
            phase = TwistDecision.Phase.REFRACTORY,
        )
        candidateStartMs = -1L
        // Gates only refuse starting; a twist that stops a running
        // recording is honored whatever the mic or wrist state says.
        return if (!s.recording && (!s.micAvailable || !s.onBody)) {
            d.copy(
                blocked = true,
                gateReason = if (!s.onBody) "offbody" else "mic_unavailable",
            )
        } else {
            d.copy(toggle = true)
        }
    }

    private fun decision(p: TwistDecision.Phase): TwistDecision =
        TwistDecision(phase = p)
}

/**
 * The twist take-end policy, split out of the audio session so the
 * send-vs-discard contract is unit-testable without an AudioRecord:
 * a stop sends the clip only when the take holds at least
 * minSpeechMs of in-band speech evidence, and a settings-hold
 * discard always wins. Everything else (silence cap, twist stop,
 * tap) funnels through the same answer, so a noise take can never
 * reach the upload queue no matter how it ends.
 */
class TwistTakePolicy(private val minSpeechMs: Long) {
    fun shouldSend(totalSpeechMs: Long, discardRequested: Boolean): Boolean =
        !discardRequested && totalSpeechMs >= minSpeechMs
}
