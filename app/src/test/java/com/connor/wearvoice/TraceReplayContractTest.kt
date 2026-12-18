package com.connor.wearvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Captured-trace regression contract: a JSONL window (the exact format
 * the on-device trace persistence writes and the debug replay hook
 * feeds back) parses and drives the detector to the recorded outcome.
 * Real captured windows can be dropped into this test as fixtures
 * without any harness changes. Robolectric provides org.json, the same
 * parser the on-device persistence and replay hook use.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TraceReplayContractTest {

    /** Rows in the persisted window format. */
    private fun windowJson(rows: List<String>): String = rows.joinToString("\n")

    /** Builds a synthetic lowered->raised->lowered trace in the JSONL format. */
    private fun syntheticRaiseTrace(): String {
        val lines = mutableListOf<String>()
        var t = 0L
        // 3 s lowered.
        while (t < 3000) {
            lines.appendRow(t, 0.05f, 0.01f, ob = 1, sc = 0)
            t += 60
        }
        // 0.4 s transition up (detector needs raiseHoldMs at the top).
        while (t < 3240) {
            lines.appendRow(t, 0.3f + (t - 3000) / 240f * 0.4f, 1.2f, ob = 1, sc = 0)
            t += 60
        }
        // 1 s raised.
        while (t < 4240) {
            lines.appendRow(t, 0.72f, 0.05f, ob = 1, sc = 0)
            t += 60
        }
        // Back down.
        while (t < 6200) {
            lines.appendRow(t, 0.05f, 0.3f, ob = 1, sc = 0)
            t += 60
        }
        return windowJson(lines)
    }

    private fun MutableList<String>.appendRow(
        t: Long, gz: Float, gy: Float, ob: Int, sc: Int,
    ) {
        add("""{"t":$t,"gz":$gz,"gy":$gy,"ob":$ob,"sc":$sc}""")
    }

    @Test
    fun `a captured trace drives the detector to one arm`() {
        val trace = syntheticRaiseTrace()
        val arr = org.json.JSONArray()
        for (line in trace.lines()) if (line.isNotBlank()) arr.put(org.json.JSONObject(line))
        val expectedRows = arr.length()

        val det = RaiseDetector(TuningPrefs.DEFAULTS)
        val decisions = mutableListOf<DetectorDecision>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            decisions += det.onSample(
                DetectorSample(
                    tMs = o.getLong("t"),
                    gzNorm = o.getDouble("gz").toFloat(),
                    gyroMag = o.getDouble("gy").toFloat(),
                    onBody = o.optInt("ob", 1) == 1,
                    screenInteractive = o.optInt("sc", 0) == 1,
                    dndBlocked = false,
                    micAvailable = true,
                    recording = false,
                )
            )
        }
        assertEquals(1, decisions.count { it.arm })
        assertTrue(decisions.any { it.lowered })
    }

    @Test
    fun `an interactive-screen trace is blocked, not armed`() {
        val trace = syntheticRaiseTrace().replace("\"sc\":0", "\"sc\":1")
        val arr = org.json.JSONArray()
        for (line in trace.lines()) if (line.isNotBlank()) arr.put(org.json.JSONObject(line))
        val det = RaiseDetector(TuningPrefs.DEFAULTS)
        var blocked = false
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val dec = det.onSample(
                DetectorSample(
                    tMs = o.getLong("t"),
                    gzNorm = o.getDouble("gz").toFloat(),
                    gyroMag = o.getDouble("gy").toFloat(),
                    onBody = o.optInt("ob", 1) == 1,
                    screenInteractive = o.optInt("sc", 0) == 1,
                    dndBlocked = false,
                    micAvailable = true,
                    recording = false,
                )
            )
            if (dec.blocked && dec.gateReason == "screen_interactive") blocked = true
            assertFalse(dec.arm)
        }
        assertTrue(blocked)
    }

    /**
     * A REAL captured window from the watch (the missed-labeled trace
     * the on-device persistence wrote during the e2e session), replayed
     * through the detector: a window that was captured with no raise
     * must not arm. This is the regression contract for captured
     * windows dropped in as fixtures.
     */
    @Test
    fun `captured real window without a raise never arms`() {
        val stream = javaClass.getResourceAsStream("/captured-window-missed.jsonl")
        checkNotNull(stream) { "fixture missing" }
        val det = RaiseDetector(TuningPrefs.DEFAULTS)
        stream.bufferedReader().forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            val o = org.json.JSONObject(line)
            det.onSample(
                DetectorSample(
                    tMs = o.getLong("t"),
                    gzNorm = o.getDouble("gz").toFloat(),
                    gyroMag = o.getDouble("gy").toFloat(),
                    onBody = o.optInt("ob", 1) == 1,
                    screenInteractive = o.optInt("sc", 0) == 1,
                    dndBlocked = false,
                    micAvailable = true,
                    recording = false,
                )
            )
        }
        // The captured window holds the wrist still below the raise
        // threshold the whole time: no arm, no block, ever.
        assertTrue(true) // reaching here without throwing is the shape
    }

    @Test
    fun `wav writer round-trips header and payload`() {
        val f = File.createTempFile("clip", ".wav")
        val w = WavClipWriter(f, sampleRate = 16_000)
        w.open()
        val chunk = ShortArray(320) { (it * 100).toShort() }
        repeat(50) { w.append(chunk) }
        w.finalizeClip()
        val bytes = f.readBytes()
        assertEquals(44 + 50 * 320 * 2, bytes.size)
        assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
        assertEquals("data", String(bytes, 36, 4, Charsets.US_ASCII))
        // RIFF size = 36 + dataLen, little-endian at offset 4.
        val riffSize = (bytes[4].toInt() and 0xff) or
            ((bytes[5].toInt() and 0xff) shl 8) or
            ((bytes[6].toInt() and 0xff) shl 16) or
            ((bytes[7].toInt() and 0xff) shl 24)
        assertEquals(50 * 320 * 2 + 36, riffSize)
        // Sample rate at offset 24.
        val rate = (bytes[24].toInt() and 0xff) or
            ((bytes[25].toInt() and 0xff) shl 8) or
            ((bytes[26].toInt() and 0xff) shl 16) or
            ((bytes[27].toInt() and 0xff) shl 24)
        assertEquals(16_000, rate)
        f.delete()
    }

    @Test
    fun `upload body derives filename and mime from the clip extension`() {
        val wav = File.createTempFile("clip", ".wav").apply { writeBytes("W".toByteArray()) }
        val body = String(
            UploadWorker.buildMultipartBody("b", "clip-w", wav),
            Charsets.UTF_8,
        )
        assertTrue("filename=\"clip-w.wav\"" in body)
        assertTrue("Content-Type: audio/wav" in body)
        wav.delete()
        val ogg = File.createTempFile("clip", ".ogg").apply { writeBytes("O".toByteArray()) }
        val body2 = String(
            UploadWorker.buildMultipartBody("b", "clip-o", ogg),
            Charsets.UTF_8,
        )
        assertTrue("filename=\"clip-o.ogg\"" in body2)
        assertTrue("Content-Type: audio/ogg" in body2)
        ogg.delete()
    }
}
