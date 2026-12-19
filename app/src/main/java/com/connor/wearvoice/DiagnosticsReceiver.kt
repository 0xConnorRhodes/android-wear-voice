package com.connor.wearvoice

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * Release-safe ADB surface for the instrumentation. Exported so adb
 * (shell uid) can reach it on non-debuggable builds, where run-as
 * cannot read the app's private files:
 *
 *   adb shell am broadcast -n com.connor.wearvoice/.DiagnosticsReceiver \
 *       -a com.connor.wearvoice.action.EXPORT_DIAGNOSTICS
 *   -> writes wearvoice-diagnostics-<ts>.jsonl into public Download;
 *      pull it with adb pull /sdcard/Download/<name>
 *
 *   adb shell am broadcast ... -a com.connor.wearvoice.action.SET_TUNING \
 *       --es key listening_window_ms --es value 2500
 *   -> TuningPrefs.set with clamping; applied value logged.
 *
 *   adb shell am broadcast ... -a com.connor.wearvoice.action.MARK_MISSED
 *   -> the explicit missed-trigger marker (same as the Settings row).
 *
 *   adb shell am broadcast ... -a com.connor.wearvoice.action.SET_TRIGGER
 *       --es mode twist|raise|off
 *   -> selects the trigger mode (same write the Settings row makes).
 *
 * The receiver only tunes detection and copies diagnostics out. It
 * exposes no server config, no clips, and no user content: the export
 * is detector traces and event lines only.
 */
class DiagnosticsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_EXPORT -> exportViaMediaStore(context)
            ACTION_SET_TUNING -> {
                val key = intent.getStringExtra("key") ?: return
                val value = intent.getStringExtra("value") ?: return
                val applied = TuningPrefs.set(context, key, value)
                Diagnostics.event(
                    context, "tuning_set",
                    mapOf("key" to key, "requested" to value, "applied" to applied),
                )
            }
            ACTION_MARK_MISSED -> {
                val tagged = Diagnostics.maybeTagMissed(context, "settings_marker")
                if (!tagged) {
                    // No recent un-armed raise: still record the
                    // marker as its own labeled window so a manual
                    // report is never silently dropped.
                    Diagnostics.onMissed(context, "settings_marker")
                    Diagnostics.event(context, "missed_marker", mapOf("recent_raise" to false))
                    Diagnostics.persistWindow(context, "missed", "marker_no_recent_raise", emptyMap())
                }
            }
            ACTION_SET_TRIGGER -> {
                // Detection control: select the trigger mode the same
                // way the settings row does, for scenarios and wear
                // tuning. No server config, no clips, no user content.
                val raw = intent.getStringExtra("mode") ?: return
                val mode = runCatching { TriggerPrefs.Mode.valueOf(raw.uppercase()) }.getOrNull() ?: run {
                    Diagnostics.event(context, "trigger_set", mapOf("requested" to raw, "applied" to null))
                    return
                }
                TriggerPrefs.setMode(context, mode)
                try {
                    when (mode) {
                        TriggerPrefs.Mode.OFF -> context.startService(
                            Intent(context, RaiseToTalkService::class.java)
                                .setAction(RaiseToTalkService.ACTION_STOP_SERVICE)
                        )
                        else -> RaiseToTalkService.ensureRunning(context, reason = "adb")
                    }
                } catch (e: Exception) {
                    // A refused background start is fine: the next
                    // activity launch upgrades the service, which then
                    // reads the already-persisted mode.
                }
                Diagnostics.event(context, "trigger_set", mapOf("mode" to mode.toString()))
            }
        }
    }

    companion object {

    /** Shared by the ADB action and the Settings export row. */
    fun exportViaMediaStore(context: Context) {
        val name = "wearvoice-diagnostics-${System.currentTimeMillis()}.jsonl"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/jsonl")
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS,
            )
        }
        try {
            val uri = context.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            )
            if (uri == null) {
                Diagnostics.event(context, "export_failed", mapOf("reason" to "insert null"))
                return
            }
            val tmp = File(context.cacheDir, "diag-export.jsonl")
            if (!Diagnostics.exportTo(context, tmp)) {
                Diagnostics.event(context, "export_failed", mapOf("reason" to "collect"))
                context.contentResolver.delete(uri, null, null)
                return
            }
            context.contentResolver.openOutputStream(uri)?.use { out ->
                tmp.inputStream().use { it.copyTo(out) }
            }
            tmp.delete()
            Diagnostics.event(context, "exported", mapOf("file" to "Download/$name"))
        } catch (e: Exception) {
            Diagnostics.event(context, "export_failed", mapOf("reason" to e.toString()))
        }
    }

        const val ACTION_EXPORT = "com.connor.wearvoice.action.EXPORT_DIAGNOSTICS"
        const val ACTION_SET_TUNING = "com.connor.wearvoice.action.SET_TUNING"
        const val ACTION_MARK_MISSED = "com.connor.wearvoice.action.MARK_MISSED"
        const val ACTION_SET_TRIGGER = "com.connor.wearvoice.action.SET_TRIGGER"
    }
}
