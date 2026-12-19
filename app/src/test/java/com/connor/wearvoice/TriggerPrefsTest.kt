package com.connor.wearvoice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The trigger mode setting: twist is the default, an install that had
 * raise explicitly off keeps its off, and the twist tuning knobs
 * clamp on every write path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TriggerPrefsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `twist is the default mode`() {
        assertEquals(TriggerPrefs.Mode.TWIST, TriggerPrefs.mode(context))
    }

    @Test
    fun `a raise-off install migrates to off`() {
        RaisePrefs.setEnabled(context, false)
        assertEquals(TriggerPrefs.Mode.OFF, TriggerPrefs.mode(context))
        // And an explicit raise-on install (the shipped default) lands
        // on twist, not raise: the twist trigger is the new default.
        RaisePrefs.setEnabled(context, true)
        assertEquals(TriggerPrefs.Mode.TWIST, TriggerPrefs.mode(context))
    }

    @Test
    fun `an explicit mode write stops consulting the raise toggle`() {
        RaisePrefs.setEnabled(context, false)
        TriggerPrefs.setMode(context, TriggerPrefs.Mode.RAISE)
        assertEquals(TriggerPrefs.Mode.RAISE, TriggerPrefs.mode(context))
    }

    @Test
    fun `modes round trip`() {
        for (m in TriggerPrefs.Mode.entries) {
            TriggerPrefs.setMode(context, m)
            assertEquals(m, TriggerPrefs.mode(context))
        }
    }

    @Test
    fun `twist tuning clamps on write`() {
        assertTrue(TuningPrefs.set(context, "twist_angle_deg", "500")!!.contains("120"))
        assertTrue(TuningPrefs.load(context).twistAngleDeg == 120f)
        TuningPrefs.set(context, "twist_window_ms", "50")
        assertEquals(300L, TuningPrefs.load(context).twistWindowMs)
        TuningPrefs.set(context, "twist_start_gyro", "99")
        assertEquals(8f, TuningPrefs.load(context).twistStartGyro)
        TuningPrefs.set(context, "twist_refractory_ms", "100")
        assertEquals(500L, TuningPrefs.load(context).twistRefractoryMs)
    }

    @Test
    fun `unknown tuning key is rejected`() {
        assertNull(TuningPrefs.set(context, "twist_nope", "1"))
    }
}
