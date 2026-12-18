package com.connor.wearvoice

import android.content.Context

/**
 * The raise-to-talk master switch, default on. Plain SharedPreferences
 * in a dedicated file so the boot receiver can read it without
 * touching anything else.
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
