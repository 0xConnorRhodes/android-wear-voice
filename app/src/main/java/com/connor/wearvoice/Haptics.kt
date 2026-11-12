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
 * HapticSettings.kt); the shapes that ship as defaults are exactly the
 * v7 cues:
 * - Recording started (ready to dictate): one 60 ms pulse.
 * - Tap to stop registered (clip queued): two 45 ms pulses with a
 *   60 ms gap between them.
 * The settings-entry cue (triple pulse on the hold-to-confirm fill
 * completing) is fixed and not configurable.
 *
 * The timings live as plain data so unit tests can pin the shapes
 * without a vibrator.
 */
internal object HapticPatterns {
    /** The v7 ready cue, now the default start pattern. */
    val DEFAULT_START = HapticPattern(pulses = 1, lengthMs = 60, gapMs = 60)

    /** The v7 stopped cue, now the default end pattern. */
    val DEFAULT_END = HapticPattern(pulses = 2, lengthMs = 45, gapMs = 60)

    /** Fixed settings-entry cue: three 45 ms pulses, 60 ms gaps. */
    val SETTINGS_ENTRY = HapticPattern(pulses = 3, lengthMs = 45, gapMs = 60)

    /** One-shot duration for the default ready cue, in milliseconds. */
    const val READY_MS = 60L

    /** Waveform timings for the default stopped cue. */
    val STOPPED_TIMINGS: LongArray = DEFAULT_END.waveformTimings()

    /** Waveform timings for the fixed settings-entry cue. */
    val SETTINGS_TIMINGS: LongArray = SETTINGS_ENTRY.waveformTimings()
}

internal object Haptics {

    /** Ready cue: plays the SAVED start pattern (v7 default if unset). */
    fun recordingStarted(context: Context) {
        play(context, HapticPrefs.load(context, CueKind.START), "recordingStarted")
    }

    /** Stopped cue: plays the SAVED end pattern (v7 default if unset). */
    fun recordingStopped(context: Context) {
        play(context, HapticPrefs.load(context, CueKind.END), "recordingStopped")
    }

    /** Settings-entry cue: the fixed triple pulse; never configurable. */
    fun settingsEntered(context: Context) {
        play(context, HapticPatterns.SETTINGS_ENTRY, "settingsEntered")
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
