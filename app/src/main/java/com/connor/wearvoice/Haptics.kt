package com.connor.wearvoice

import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log

/**
 * Haptic cues for the eyes-free flow: a complication tap or a long
 * press launches straight into recording, and a tap stops and sends.
 * Neither moment should need a look at the screen.
 *
 * The start and end cues are user-configurable since v8 (see
 * HapticSettings.kt). The shapes that shipped as the v7 cues were a
 * single 60 ms pulse at start and a double pulse at stop; since v9
 * BOTH cues default to the Double shape (the preferred default):
 * - Recording started (ready to dictate): two 45 ms pulses with a
 *   60 ms gap between them.
 * - Tap to stop registered (clip queued): two 45 ms pulses with a
 *   60 ms gap between them.
 * The settings-entry cue (triple pulse on the hold-to-confirm fill
 * completing) is fixed and not configurable.
 *
 * The timings live as plain data so unit tests can pin the shapes
 * without a vibrator.
 */
internal object HapticPatterns {
    /** Default start pattern: Double since v9 (the v7 cue was 1 x 60 ms). */
    val DEFAULT_START = HapticPattern(pulses = 2, lengthMs = 45, gapMs = 60)

    /** Default end pattern: Double (the v7 stopped cue, unchanged). */
    val DEFAULT_END = HapticPattern(pulses = 2, lengthMs = 45, gapMs = 60)

    /** Fixed settings-entry cue: three 45 ms pulses, 60 ms gaps. */
    val SETTINGS_ENTRY = HapticPattern(pulses = 3, lengthMs = 45, gapMs = 60)

    /** Fixed silence-warning cue: a single short pulse, distinct from
     * the double-pulse start/end cues. Fires once per silence run
     * shortly before an impending silence stop of a dictation take. */
    val SILENCE_WARN = HapticPattern(pulses = 1, lengthMs = 30, gapMs = 30)

    /** Waveform timings for the default start cue. */
    val START_TIMINGS: LongArray = DEFAULT_START.waveformTimings()

    /** Waveform timings for the default stopped cue. */
    val STOPPED_TIMINGS: LongArray = DEFAULT_END.waveformTimings()

    /** Waveform timings for the fixed settings-entry cue. */
    val SETTINGS_TIMINGS: LongArray = SETTINGS_ENTRY.waveformTimings()
}

internal object Haptics {

    /** Ready cue: plays the SAVED start pattern (Double default if unset). */
    fun recordingStarted(context: Context) {
        play(context, HapticPrefs.load(context, CueKind.START), "recordingStarted")
    }

    /** Stopped cue: plays the SAVED end pattern (Double default if unset). */
    fun recordingStopped(context: Context) {
        play(context, HapticPrefs.load(context, CueKind.END), "recordingStopped")
    }

    /** Settings-entry cue: the fixed triple pulse; never configurable. */
    fun settingsEntered(context: Context) {
        play(context, HapticPatterns.SETTINGS_ENTRY, "settingsEntered")
    }

    /** Silence warning: the fixed single short pulse; never configurable. */
    fun silenceWarning(context: Context) {
        play(context, HapticPatterns.SILENCE_WARN, "silenceWarning")
    }

    /** Settings-screen preview of an arbitrary pattern. */
    fun preview(context: Context, pattern: HapticPattern) {
        play(context, pattern, "preview")
    }

    /**
     * Play any pattern, logging the effective shape under the
     * WearVoiceHaptics tag at the moment the effect is handed to the
     * Vibrator service (this is what the emulator e2e asserts on; the
     * emulator has no physical vibrator). Off patterns log and skip.
     */
    fun play(context: Context, pattern: HapticPattern, label: String) {
        if (pattern.isOff) {
            Log.i("WearVoiceHaptics", "$label: off, no vibration")
            return
        }
        Log.i(
            "WearVoiceHaptics",
            "$label: ${pattern.describe()} waveform=${pattern.waveformTimings().toList()}",
        )
        val effect = if (pattern.pulses == 1) {
            VibrationEffect.createOneShot(pattern.lengthMs, VibrationEffect.DEFAULT_AMPLITUDE)
        } else {
            VibrationEffect.createWaveform(pattern.waveformTimings(), -1)
        }
        vibrate(context, effect)
    }

    private fun vibrate(context: Context, effect: VibrationEffect) {
        try {
            @Suppress("DEPRECATION")
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                ?: return
            if (!vibrator.hasVibrator()) return
            vibrator.vibrate(effect)
        } catch (_: Exception) {
            // Haptics are a cue, never a blocker: a missing or failed
            // vibrator must not affect recording or sending.
        }
    }
}
