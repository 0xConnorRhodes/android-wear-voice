package com.connor.wearvoice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.robolectric.RobolectricTestRunner
import org.junit.runner.RunWith

/**
 * Pins the server settings store: nothing configured until both the
 * URL and the token are saved, values survive a reload (they are what
 * persists across app updates), trim-on-save, and clear removes both.
 */
@RunWith(RobolectricTestRunner::class)
class ServerPrefsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun nothingConfiguredByDefault() {
        assertNull(ServerPrefs.load(context))
        assertNull(ServerPrefs.savedBaseUrl(context))
    }

    @Test
    fun saveThenLoadRoundTrips() {
        ServerPrefs.save(context, "https://voice.example.com", "token-1")
        assertEquals("https://voice.example.com" to "token-1", ServerPrefs.load(context))
        assertEquals("https://voice.example.com", ServerPrefs.savedBaseUrl(context))
    }

    @Test
    fun blankTokenCountsAsUnconfigured() {
        ServerPrefs.save(context, "https://voice.example.com", "")
        assertNull(ServerPrefs.load(context))
    }

    @Test
    fun valuesAreTrimmedOnSave() {
        ServerPrefs.save(context, "  https://voice.example.com  ", "  token  ")
        assertEquals("https://voice.example.com" to "token", ServerPrefs.load(context))
    }

    @Test
    fun clearRemovesEverything() {
        ServerPrefs.save(context, "https://voice.example.com", "token-1")
        ServerPrefs.clear(context)
        assertNull(ServerPrefs.load(context))
        assertNull(ServerPrefs.savedBaseUrl(context))
    }
}
