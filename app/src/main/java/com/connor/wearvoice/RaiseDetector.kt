package com.connor.wearvoice

/**
 * The raise detector: a pure state machine over per-sample wrist
 * orientation and watch state. It knows nothing about Android sensor
 * plumbing; the service feeds it DetectorSamples and acts on
 * DetectorDecisions. Every knob comes from TuningPrefs.Tuning so
 * threshold iterations are data changes, not code changes.
 *
 * Model: a wrist raise rotates the watch face toward the user, which
 * shows up as the gravity vector's component along the screen normal
 * (gzNorm) rising from a side/down value toward 1. The detector arms
 * only on the transition lowered -> raised: it must have seen the
 * wrist DOWN (gzNorm below lowerThreshold, held minDownMs) first, so
 * a service start while the arm is already up never arms, and a
 * second raise cannot arm until the wrist came down again. After the
 * raise threshold holds for raiseHoldMs (which rejects the brief
 * oscillations of walking with a relaxed arm), the gates are checked;
 * a gate that refuses the arm is reported as a labeled rejection, not
 * swallowed, because those rejections are exactly the
 * missed-trigger candidates the instrumentation exists to catch.
 */
data class DetectorSample(
    /** Monotonic sample time, any epoch consistent within one run. */
    val tMs: Long,
    /** gravity.z / |gravity| in device frame: ~1 screen up, ~0 side, negative screen down. */
    val gzNorm: Float,
    /** |gyroscope| in rad/s, 0 when the sensor is absent. */
    val gyroMag: Float,
    /** Whether the watch reports on-wrist. Absent sensor means true. */
    val onBody: Boolean,
    /** Whether the screen is currently interactive (user already engaged). */
    val screenInteractive: Boolean,
    /** Whether do-not-disturb / bedtime is active and should block arming. */
    val dndBlocked: Boolean,
    /** Whether the microphone can actually be opened right now. */
    val micAvailable: Boolean,
    /** Whether a recording is currently running (own or the activity's). */
    val recording: Boolean,
)

/** One detector output per input sample. */
data class DetectorDecision(
    /** True exactly once per raise, at the moment the arm decision is made. */
    val arm: Boolean = false,
    /** True when a raise completed but a gate refused the arm. */
    val blocked: Boolean = false,
    /** The refusing gate's name, empty when not blocked. */
    val gateReason: String = "",
    /** True when the wrist returned to the lowered state. */
    val lowered: Boolean = false,
    /** True when a raise completed but no lowered period preceded it
     * in this detector's lifetime (service start or a tuning reload
     * with the arm already up). Never arms; the service logs it as
     * its own event so these are visible in the export. */
    val raiseWithoutDown: Boolean = false,
    /** Whether a completed lowered period has been seen since the
     * last arm or block. Exported on every decision so a stuck
     * "lowered happened but nothing re-armed" state is readable
     * straight from the event log. */
    val sawDown: Boolean = false,
    /** Detector phase after this sample, for logs and tests. */
    val phase: Phase = Phase.UNKNOWN,
) {
    enum class Phase { UNKNOWN, DOWN, RAISING, RAISED, LISTENING }
}

class RaiseDetector(private val tuning: TuningPrefs.Tuning) {

    private var phase: DetectorDecision.Phase = DetectorDecision.Phase.UNKNOWN

    // Unset sentinels are -1, not 0: a trace clock may legitimately
    // start at t=0, and a 0 sentinel re-anchors the hold window on
    // every sample (the recorded sentinel-learning failure mode).
    private var candidateSinceMs = -1L
    private var downSinceMs = -1L
    private var lastArmOrBlockMs = 0L

    /** A completed lowered period was observed since the last arm/block. */
    private var sawDown = false

    val currentPhase: DetectorDecision.Phase get() = phase

    /** Feed one sample, get the decision. Pure: no clocks of its own. */
    fun onSample(s: DetectorSample): DetectorDecision {
        val d = decide(s)
        // Export the re-arm eligibility with every decision, not only
        // where it was consumed, so the log can show a lowered period
        // that failed to re-arm anything.
        return d.copy(sawDown = sawDown)
    }

    private fun decide(s: DetectorSample): DetectorDecision {
        // Track the lowered state: gzNorm must stay under the lower
        // threshold for minDownMs before the detector treats the wrist
        // as down. Phase DOWN is the only re-arm source.
        if (s.gzNorm <= tuning.lowerThreshold) {
            if (downSinceMs < 0L) downSinceMs = s.tMs
            val heldDown = s.tMs - downSinceMs >= tuning.minDownMs
            val wasRaised = phase == DetectorDecision.Phase.RAISED ||
                phase == DetectorDecision.Phase.LISTENING
            if (heldDown) {
                phase = DetectorDecision.Phase.DOWN
                sawDown = true
            }
            val lowered = wasRaised && phase == DetectorDecision.Phase.DOWN
            candidateSinceMs = -1L
            return DetectorDecision(lowered = lowered, phase = phase)
        } else {
            downSinceMs = -1L
        }

        // Below the raise threshold while not down: between the
        // hysteresis bands, no candidate.
        if (s.gzNorm < tuning.raiseThreshold) {
            if (phase == DetectorDecision.Phase.RAISING) {
                phase = DetectorDecision.Phase.DOWN
            }
            candidateSinceMs = -1L
            return DetectorDecision(phase = phase)
        }

        // At or above the raise threshold: hold the orientation for
        // raiseHoldMs before treating it as a completed raise. This is
        // what keeps walking jitter from arming: the wrist spends most
        // of a walk cycle out of the raised orientation.
        if (candidateSinceMs < 0L) candidateSinceMs = s.tMs
        val held = s.tMs - candidateSinceMs >= tuning.raiseHoldMs
        if (!held) {
            phase = DetectorDecision.Phase.RAISING
            return DetectorDecision(phase = phase)
        }

        if (phase == DetectorDecision.Phase.RAISED || phase == DetectorDecision.Phase.LISTENING) {
            // Already decided for this raise; wait for the wrist to
            // come down before considering another arm.
            return DetectorDecision(phase = phase)
        }

        phase = DetectorDecision.Phase.RAISED
        lastArmOrBlockMs = s.tMs

        // A raise only exists if a lowered period came first. Service
        // start with the arm already up is not a raise event: stay
        // quiet (no arm, no block, so it cannot pollute the
        // missed-trigger dataset) but say WHY: this used to return
        // silently, and a silent raise candidate is invisible in the
        // export.
        if (!sawDown) {
            return DetectorDecision(raiseWithoutDown = true, phase = phase)
        }
        sawDown = false

        // Gates, in the order Connor would reason about them. Each
        // refusal is reported so the event log can label the sensor
        // window as a missed-trigger candidate.
        val reason = when {
            !s.onBody -> "offbody"
            s.recording -> "recording"
            s.dndBlocked -> "dnd"
            !s.micAvailable -> "mic_unavailable"
            else -> ""
        }
        return if (reason.isEmpty()) {
            DetectorDecision(arm = true, phase = phase)
        } else {
            DetectorDecision(blocked = true, gateReason = reason, phase = phase)
        }
    }
}
