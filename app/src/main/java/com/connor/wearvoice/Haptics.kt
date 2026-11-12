package com.connor.wearvoice

import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log

/**
 * Haptic cues for the eyes-free flow (v7): a long press or a
 * complication tap launches straight into recording, and a tap stops
 * and sends. Neither moment should need a look at the screen.
 *
 * The two cues are deliberately distinct and both brief:
 * - Recording started (ready to dictate): one 60 ms pulse.
 * - Tap to stop registered (clip queued): two 45 ms pulses with a
 *   60 ms gap between them (150 ms total).
 *
 * The timings live here as plain data so unit tests can pin the
 * shapes without a vibrator.
 */
internal object HapticPatterns {
    /** One-shot duration for the ready cue, in milliseconds. */
    const val READY_MS = 60L

    /**
     * Waveform timings for the stopped cue: wait, vibrate, pause,
     * vibrate. The first value is the initial delay (0).
     */
    val STOPPED_TIMINGS = longArrayOf(0L, 45L, 60L, 45L)
}

internal object Haptics {

    fun recordingStarted(context: Context) {
        Log.i("WearVoiceHaptics", "recordingStarted: one ${HapticPatterns.READY_MS}ms pulse")
        vibrate(
            context,
            VibrationEffect.createOneShot(
                HapticPatterns.READY_MS,
                VibrationEffect.DEFAULT_AMPLITUDE,
            ),
        )
    }

    fun recordingStopped(context: Context) {
        Log.i("WearVoiceHaptics", "recordingStopped: two-pulse waveform ${HapticPatterns.STOPPED_TIMINGS.toList()}")
        vibrate(
            context,
            VibrationEffect.createWaveform(HapticPatterns.STOPPED_TIMINGS, -1),
        )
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
