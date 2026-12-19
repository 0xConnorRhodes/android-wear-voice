package com.connor.wearvoice

import android.content.Context

/**
 * The old raise-to-talk master switch, kept as the migration source
 * for TriggerPrefs: an install where raise was turned off maps to
 * TriggerPrefs.Mode.OFF so the twist trigger never switches itself on
 * over an explicit off. New code reads the trigger mode, not this
 * file; the raise detector itself stays selectable through
 * TriggerPrefs.Mode.RAISE.
 */
object RaisePrefs {
    private const val FILE = "raise"
    private const val KEY_ENABLED = "enabled"

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }
}
