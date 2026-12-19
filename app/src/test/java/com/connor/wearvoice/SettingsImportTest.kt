package com.connor.wearvoice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The settings bundle: parse (format, app-id rejection, scalar
 * coercion) and apply through the same prefs save the server editor
 * uses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsImportTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun clearPrefs() {
        context.getSharedPreferences("server", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun bundle(fields: String, appId: String = SettingsImport.APP_ID) = """
        {"appId": "$appId", "formatVersion": 1, "fields": {$fields}}
    """.trimIndent()

    @Test
    fun parseValidBundle() {
        val parsed = SettingsImport.parse(
            bundle("\"Server URL\": \"https://api.example.com\", \"Token\": \"tok-1\"")
        )
        assertEquals(SettingsImport.APP_ID, parsed.appId)
        assertEquals(1, parsed.formatVersion)
        assertEquals("https://api.example.com", parsed.fields["Server URL"])
        assertEquals("tok-1", parsed.fields["Token"])
    }

    @Test
    fun wrongAppIsRejectedByName() {
        try {
            SettingsImport.parse(
                bundle("\"Server URL\": \"x\"", appId = "com.connor.notes")
            )
            fail("expected WrongAppException")
        } catch (e: WrongAppException) {
            assertEquals("com.connor.notes", e.bundleAppId)
            assertTrue(e.message!!.contains("com.connor.notes"))
        }
    }

    @Test
    fun malformedAndUnversionedFilesAreRefused() {
        for (text in listOf(
            "not json at all",
            "{\"fields\": {}}",
            "{\"appId\": \"${SettingsImport.APP_ID}\"}",
            "{\"appId\": \"${SettingsImport.APP_ID}\", \"formatVersion\": 2, \"fields\": {}}",
            "{\"appId\": \"${SettingsImport.APP_ID}\", \"formatVersion\": 1}",
            "{\"appId\": \"${SettingsImport.APP_ID}\", \"formatVersion\": 1, " +
                "\"fields\": {\"Token\": {\"nested\": true}}}",
        )) {
            try {
                SettingsImport.parse(text)
                fail("expected InvalidBundleException for: $text")
            } catch (expected: InvalidBundleException) {
                // one of the six malformed shapes above
            } catch (wrong: WrongAppException) {
                fail("wrong-app rejection must not fire for: $text")
            }
        }
    }

    @Test
    fun applyWritesTheSamePrefsTheServerEditorSaves() {
        val parsed = SettingsImport.parse(
            bundle(
                "\"Server URL\": \"https://api.example.com\", \"Token\": \"tok-1\"," +
                    "\"futureField\": \"ignored\""
            )
        )
        val applied = SettingsImport.apply(parsed, context)
        assertEquals(listOf("Server URL", "Token"), applied)
        assertEquals(
            "https://api.example.com" to "tok-1",
            ServerPrefs.load(context),
        )
    }

    @Test
    fun fieldSectionsCoverEveryKnownField() {
        assertEquals(
            setOf("Server URL", "Token"),
            SettingsImport.FIELD_SECTIONS.keys,
        )
        assertEquals(
            setOf("Upload server"),
            SettingsImport.FIELD_SECTIONS.values.toSet(),
        )
    }
}
