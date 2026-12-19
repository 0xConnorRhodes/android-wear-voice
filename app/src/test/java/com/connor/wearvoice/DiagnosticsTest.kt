package com.connor.wearvoice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RobolectricTestRunner
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/**
 * The local instrumentation store: counters, bounded event log, labeled
 * trace windows, and the missed-trigger marker. These are the surfaces
 * reliability tuning reads; the tests pin their shape and bounds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiagnosticsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `counters bump and read back`() {
        Diagnostics.onArm(context, "raise")
        Diagnostics.onArm(context, "raise")
        Diagnostics.onConfirmed(context, "raise")
        Diagnostics.onServiceStart(context)
        val rows = Diagnostics.counters(context).joinToString("\n")
        assertTrue("Arms: 2" in rows)
        assertTrue("Speech confirmed: 1" in rows)
        assertTrue("Service starts: 1" in rows)
    }

    @Test
    fun `event log is bounded and rotates`() {
        // The rotation threshold is 512 KB; write a few fat events and
        // confirm the file exists, is bounded, and the rotated
        // generation appears when the cap is crossed.
        val fat = "x".repeat(60_000)
        repeat(12) { Diagnostics.event(context, "fat_event", mapOf("blob" to fat)) }
        val dir = File(context.filesDir, "diagnostics")
        val events = File(dir, "events.jsonl")
        val rotated = File(dir, "events.old.jsonl")
        assertTrue(events.isFile)
        assertTrue(
            "events.jsonl must stay under 512KB after rotation",
            events.length() <= 512L * 1024,
        )
        // 12 x ~60KB crosses the cap once: exactly one rotated generation.
        assertTrue(rotated.isFile)
    }

    @Test
    fun `trace ring stays bounded`() {
        Diagnostics.traceClear()
        val t0 = 1_000_000L
        repeat(2000) {
            Diagnostics.traceAppend(
                Diagnostics.TraceRow(t0 + it * 60, 0.5f, 0.1f, true, false)
            )
        }
        val snap = Diagnostics.traceSnapshot()
        assertTrue(snap.size <= 1500)
        // Newest at the end, monotonic.
        assertEquals(t0 + 1999 * 60, snap.last().tMs)
        assertTrue(snap.zipWithNext().all { (a, b) -> a.tMs <= b.tMs })
    }

    @Test
    fun `persistWindow writes a labeled dataset row and prunes`() {
        Diagnostics.traceClear()
        repeat(10) {
            Diagnostics.traceAppend(
                Diagnostics.TraceRow(1_000L + it, 0.2f, 0f, true, false)
            )
        }
        assertTrue(Diagnostics.persistWindow(context, "triggered", "arm", mapOf("gz" to 0.2f)))
        val files = Diagnostics.windowFiles(context)
        assertEquals(1, files.size)
        val (header, rows) = Diagnostics.parseWindow(files[0])
        assertEquals("triggered", header.getString("label"))
        assertEquals("arm", header.getString("event"))
        assertEquals(10, rows.size)
        assertEquals(0.2f, rows[0].gzNorm, 1e-6f)
    }

    @Test
    fun `missed marker tags a recent unarmed raise without touching a new recording`() {
        Diagnostics.traceClear()
        repeat(10) {
            Diagnostics.traceAppend(
                Diagnostics.TraceRow(1_000L + it, 0.6f, 0.1f, true, true)
            )
        }
        Diagnostics.lastUnarmedRaiseMs = System.currentTimeMillis() - 1000
        Diagnostics.lastUnarmedRaiseReason = "screen_interactive"
        val before = File(context.filesDir, "diagnostics/windows").listFiles()?.size ?: 0
        assertTrue(Diagnostics.maybeTagMissed(context, "activity_launch"))
        val files = File(context.filesDir, "diagnostics/windows").listFiles().orEmpty()
        assertEquals(before + 1, files.size)
        val (header, _) = Diagnostics.parseWindow(files.last())
        assertEquals("missed", header.getString("label"))
        // The marker is consumed: a second call does nothing.
        assertFalse(Diagnostics.maybeTagMissed(context, "activity_launch"))
    }

    @Test
    fun `stale unarmed raises are not tagged`() {
        Diagnostics.lastUnarmedRaiseMs = System.currentTimeMillis() - 60_000
        assertFalse(Diagnostics.maybeTagMissed(context, "activity_launch"))
    }

    @Test
    fun `export bundles counters events and windows`() {
        Diagnostics.onArm(context, "raise")
        Diagnostics.event(context, "arm", mapOf("source" to "raise", "gz" to 0.7))
        Diagnostics.traceClear()
        Diagnostics.traceAppend(Diagnostics.TraceRow(1L, 0.3f, 0f, true, false))
        Diagnostics.persistWindow(context, "discarded", "discard:no_speech", emptyMap())
        val dest = File.createTempFile("export", ".jsonl")
        assertTrue(Diagnostics.exportTo(context, dest))
        val text = dest.readText()
        assertTrue("\"type\":\"export\"" in text)
        assertTrue("\"event\":\"arm\"" in text)
        assertTrue("\"label\":\"discarded\"" in text)
        dest.delete()
    }

    @Test
    fun `tuning set clamps and persists through the ADB path`() {
        val applied = TuningPrefs.set(context, "listening_window_ms", "99999")
        assertEquals("6000ms", applied)
        assertEquals(6000L, TuningPrefs.load(context).listeningWindowMs)
        assertEquals(null, TuningPrefs.set(context, "no_such_key", "1"))
        assertEquals(null, TuningPrefs.set(context, "raise_threshold", "not-a-number"))
        val clamped = TuningPrefs.set(context, "raise_threshold", "0.99")
        assertEquals("0.8", clamped)
        assertEquals(0.8f, TuningPrefs.load(context).raiseThreshold, 1e-6f)
    }

    @Test
    fun `tuning set hot-reloads the detector without a service restart`() {
        val svc = org.robolectric.Robolectric.buildService(RaiseToTalkService::class.java)
            .create()
            .startCommand(0, 0)
        val events = File(context.filesDir, "diagnostics/events.jsonl")
        events.delete()
        val startsBefore = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE)
            .getInt("service_starts", 0)

        TuningPrefs.set(context, "min_down_ms", "700")

        val text = if (events.isFile) events.readText() else ""
        assertTrue("tuning_reloaded event missing: $text", "\"event\":\"tuning_reloaded\"" in text)
        val startsAfter = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE)
            .getInt("service_starts", 0)
        assertEquals("a restart is not a reload", startsBefore, startsAfter)
        svc.destroy()
    }

    @Test
    fun `raise without down is counted`() {
        Diagnostics.onRaiseWithoutDown(context)
        val rows = Diagnostics.counters(context).joinToString("\n")
        assertTrue("Raises w/o lowered: 1" in rows)
    }

    @Test
    fun `window meta carries a chunk rms series`() {
        Diagnostics.traceClear()
        Diagnostics.traceAppend(Diagnostics.TraceRow(1L, 0.3f, 0f, true, false))
        val dir = File(context.filesDir, "diagnostics/windows")
        dir.deleteRecursively()
        dir.mkdirs()
        // A JSONArray rides through the meta wrap intact: this is how
        // the listening-window energy shape reaches the export.
        val series = org.json.JSONArray(listOf(0.003, 0.077, 0.077, 0.077))
        assertTrue(Diagnostics.persistWindow(context, "triggered", "upload:silence", mapOf("audio_rms" to series)))
        val (header, _) = Diagnostics.parseWindow(dir.listFiles()!!.first())
        val persisted = header.getJSONObject("meta").getJSONArray("audio_rms")
        assertEquals(4, persisted.length())
        assertTrue(kotlin.math.abs(persisted.getDouble(1) - 0.077) < 1e-9)
    }
}
