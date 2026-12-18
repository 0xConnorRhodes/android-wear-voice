package com.connor.wearvoice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restarts the raise-to-talk service after a reboot. Boot is a
 * background start: the service comes up with the specialUse
 * foreground type only (sensors work, microphone does not until the
 * next while-in-use moment), which RaiseToTalkService documents in
 * its mic-authorization logging.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        RaiseToTalkService.ensureRunning(context, reason = "boot")
    }
}
