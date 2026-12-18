package com.connor.wearvoice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject

/**
 * Debug-only test hooks. The class ships in the main source set but is
 * registered ONLY in app/src/debug/AndroidManifest.xml, which the
 * manifest merger folds into debug builds alone: the release build has
 * no receiver entry, so release installs cannot replay or inject.
 * These hooks exist because stock ADB cannot inject accelerometer data
 * (or audio) into a retail watch, yet the full detector path must be
 * exercisable from the desk on real hardware.
 *
 *   adb shell am broadcast -n com.connor.wearvoice/.DebugHooksReceiver \
 *       -a com.connor.wearvoice.debug.REPLAY_TRACE \
 *       --es trace "$(cat raise.jsonl)" --ef speed 8
 *   (or --es window <name-of-persisted-window-file> to replay a
 *    captured window from the app's own dataset)
 *
 *   adb shell am broadcast -n com.connor.wearvoice/.DebugHooksReceiver \
 *       -a com.connor.wearvoice.debug.INJECT_AUDIO \
 *       --es pattern speech --el ms 1500
 *
 * The replay feeds synthetic gravity/gyro samples through the SAME
 * detector input path live sensor events take (onGravitySample's
 * sibling onReplayedGravity), with gate inputs (screen, on-body) taken
 * from the trace rows. Injection feeds synthetic 20 ms chunks through
 * the same read-consume loop as live microphone audio.
 */
class DebugHooksReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_REPLAY_TRACE -> {
                val trace = resolveTrace(context, intent) ?: return
                val svc = Intent(context, RaiseToTalkService::class.java)
                    .setAction(RaiseToTalkService.ACTION_REPLAY_TRACE)
                    .putExtra("trace", trace)
                    .putExtra("speed", intent.getFloatExtra("speed", 8f))
                deliverToService(context, svc)
            }
            ACTION_INJECT_AUDIO -> {
                val svc = Intent(context, RaiseToTalkService::class.java)
                    .setAction(RaiseToTalkService.ACTION_INJECT_AUDIO)
                    .putExtra(
                        "pattern",
                        intent.getStringExtra("pattern") ?: RaiseToTalkService.AudioInjector.PATTERN_SPEECH,
                    )
                    .putExtra("ms", intent.getLongExtra("ms", 1500L))
                deliverToService(context, svc)
            }
        }
    }

    /**
     * The service is a sticky foreground service and the hooks assume
     * it is running (the usual flow: launch any app surface once).
     * A background start attempt is still made for convenience, but a
     * refusal is logged, not fatal.
     */
    private fun deliverToService(context: Context, svc: Intent) {
        try {
            RaiseToTalkService.ensureRunning(context, reason = "debug")
        } catch (e: Exception) {
            Diagnostics.event(context, "debug_hook_start_refused", mapOf("error" to e.toString()))
        }
        try {
            context.startService(svc)
        } catch (e: Exception) {
            Diagnostics.event(
                context, "debug_hook_error",
                mapOf("error" to e.toString(), "hint" to "service not running"),
            )
        }
    }

    /** Trace from the extra (base64 or raw), or from a persisted window file. */
    private fun resolveTrace(context: Context, intent: Intent): String? {
        intent.getStringExtra("trace_b64")?.let {
            return String(android.util.Base64.decode(it, android.util.Base64.DEFAULT))
        }
        intent.getStringExtra("trace")?.let { return it }
        val window = intent.getStringExtra("window") ?: return null
        val file = Diagnostics.windowFiles(context).firstOrNull { it.name == window }
            ?: run {
                Diagnostics.event(context, "debug_replay_error", mapOf("error" to "window not found: $window"))
                return null
            }
        return try {
            val (_, rows) = Diagnostics.parseWindow(file)
            JSONArray().also { arr -> rows.forEach { arr.put(it.toJson()) } }.toString()
        } catch (e: Exception) {
            Diagnostics.event(context, "debug_replay_error", mapOf("error" to e.toString()))
            null
        }
    }

    companion object {
        const val ACTION_REPLAY_TRACE = "com.connor.wearvoice.debug.REPLAY_TRACE"
        const val ACTION_INJECT_AUDIO = "com.connor.wearvoice.debug.INJECT_AUDIO"
    }
}
