package com.connor.wearvoice

import android.content.Context

/**
 * The upload target the owner configures in Settings: a server base
 * URL (the app POSTs clips to <base>/wear/voice) and the token it
 * presents in the x-wear-token header. Plain SharedPreferences,
 * app-private; nothing is baked into the build, and the values
 * survive app updates.
 *
 * Until both values are saved, the app records and queues clips but
 * attempts no upload (see UploadWorker).
 */
internal object ServerPrefs {
    private const val FILE = "server"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_TOKEN = "token"

    /** (baseUrl, token), or null while either value is unset or blank. */
    fun load(context: Context): Pair<String, String>? {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val baseUrl = prefs.getString(KEY_BASE_URL, null)?.trim().orEmpty()
        val token = prefs.getString(KEY_TOKEN, null)?.trim().orEmpty()
        return if (baseUrl.isEmpty() || token.isEmpty()) null else baseUrl to token
    }

    /** The saved base URL, for the Settings summary row; null when unset. */
    fun savedBaseUrl(context: Context): String? {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return prefs.getString(KEY_BASE_URL, null)?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun save(context: Context, baseUrl: String, token: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_BASE_URL, baseUrl.trim())
            .putString(KEY_TOKEN, token.trim())
            .apply()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
