package com.connor.wearvoice

import android.content.Intent
import android.content.pm.PackageManager
import android.service.voice.VoiceInteractionService
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Default-assistant qualification (v6): the app must be enumerable by
 * the Wear OS default-apps picker and holdable as the assistant role.
 * That rests on two manifest facts, both asserted here against the
 * real merged manifest Robolectric loads:
 *
 * 1. An activity in this package resolves ACTION_ASSIST (the picker
 *    enumerates activities, and the assist trigger fires this intent).
 * 2. The VoiceInteractionService is declared with the
 *    BIND_VOICE_INTERACTION permission (the phone-style qualification).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AssistantEntryTest {

    private val pm: PackageManager =
        ApplicationProvider.getApplicationContext<android.content.Context>().packageManager

    @Test
    fun assistIntentResolvesToThisPackage() {
        val intent = Intent(Intent.ACTION_ASSIST)
        @Suppress("DEPRECATION")
        val resolved = pm.queryIntentActivities(intent, 0)
        val mine = resolved.filter { it.activityInfo.packageName == "com.connor.wearvoice" }
        assertTrue(
            "ACTION_ASSIST must resolve to a wearvoice activity, got: " +
                resolved.map { it.activityInfo.name },
            mine.isNotEmpty(),
        )
        assertEquals(
            "com.connor.wearvoice.AssistActivity",
            mine.first().activityInfo.name,
        )
    }

    @Test
    fun voiceInteractionServiceIsDeclaredWithBindPermission() {
        val intent = Intent(VoiceInteractionService.SERVICE_INTERFACE)
        @Suppress("DEPRECATION")
        val resolved = pm.queryIntentServices(intent, PackageManager.GET_META_DATA)
        val mine = resolved.filter { it.serviceInfo.packageName == "com.connor.wearvoice" }
        assertTrue(
            "VoiceInteractionService must be declared, got: " +
                resolved.map { it.serviceInfo.name },
            mine.isNotEmpty(),
        )
        val info = mine.first().serviceInfo
        assertEquals(
            "com.connor.wearvoice.WearVoiceInteractionService",
            info.name,
        )
        assertEquals(
            android.Manifest.permission.BIND_VOICE_INTERACTION,
            info.permission,
        )
        assertNotNull(
            "android.voice_interaction meta-data (the service config) is required",
            info.metaData?.getInt("android.voice_interaction"),
        )
    }
}
