package com.connor.wearvoice

import android.content.Context

/**
 * The trigger mode: which deliberate gesture starts a recording.
 *
 * - [Mode.TWIST] (default): a wrist twist starts recording and a
 *   second twist stops and sends it.
 * - [Mode.RAISE]: the raise-to-talk detector, kept selectable after
 *   twist shipped. Not the default any more: raise could not tell
 *   deliberate arms from everyday motion well enough (the 2026-12-19
 *   wear test), so it became an explicit choice instead of the
 *   shipped behavior.
 * - [Mode.OFF]: the service stays down.
 *
 * Exactly one mode fires; there is no combination where raise and
 * twist both listen. A plain boolean per detector would have allowed
 * that state, so the mode is one enum, and the settings screen
 * cycles it.
 *
 * Migration: installs from before twist only had the RaisePrefs
 * toggle. An install where the wearer had turned raise off keeps its
 * off state (mapped to OFF); everyone else lands on TWIST. After the
 * first trigger-mode write the raise file is no longer consulted.
 */
object TriggerPrefs {
    private const val FILE = "trigger"
    private const val KEY_MODE = "mode"

    enum class Mode { TWIST, RAISE, OFF }

    fun mode(context: Context): Mode {
        val p = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (p.contains(KEY_MODE)) {
            return runCatching {
                Mode.valueOf(p.getString(KEY_MODE, Mode.TWIST.name)!!)
            }.getOrDefault(Mode.TWIST)
        }
        // First read after an upgrade: carry the old raise toggle's
        // state over instead of silently switching a raise-off user
        // onto the new trigger.
        return if (RaisePrefs.enabled(context)) Mode.TWIST else Mode.OFF
    }

    fun setMode(context: Context, mode: Mode) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_MODE, mode.name)
            .apply()
    }
}
