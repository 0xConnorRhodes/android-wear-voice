package com.connor.wearvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pins the multipart wire format of the watch upload: the parts the
 * server parses (clip_id, audio/ogg, and the record-time stamp when
 * one exists). The watch sends no source part; the server defaults
 * source to "watch". The server's wear_voice tests pin the same
 * contract from the receiving side.
 */
class UploadWorkerBodyTest {

    private fun partValues(body: String, name: String): List<String> {
        val parts = body.split("--wearvoice-boundary")
        return parts.mapNotNull { part ->
            val marker = "name=\"$name\""
            if (marker !in part) return@mapNotNull null
            val payloadStart = part.indexOf("\r\n\r\n")
            if (payloadStart < 0) return@mapNotNull null
            part.substring(payloadStart + 4).removeSuffix("\r\n")
        }
    }

    @Test
    fun audioOnlyBodyHasClipIdAndAudio() {
        val audio = File.createTempFile("clip", ".ogg").apply { writeBytes("AUDIO".toByteArray()) }
        val body = String(
            UploadWorker.buildMultipartBody("wearvoice-boundary", "clip-1", audio),
            Charsets.UTF_8,
        )
        assertEquals(listOf("clip-1"), partValues(body, "clip_id"))
        assertEquals(listOf("AUDIO"), partValues(body, "file"))
        assertTrue("filename=\"clip-1.ogg\"" in body)
        assertTrue("Content-Type: audio/ogg" in body)
        assertTrue(body.trimEnd().endsWith("--wearvoice-boundary--"))
        audio.delete()
    }

    @Test
    fun recordedAtStampRidesTheBodyVerbatim() {
        val audio = File.createTempFile("clip", ".ogg").apply { writeBytes("AUDIO".toByteArray()) }
        val stamp = 1_764_000_000_123L
        val body = String(
            UploadWorker.buildMultipartBody("wearvoice-boundary", "clip-9", audio, stamp),
            Charsets.UTF_8,
        )
        assertEquals(listOf(stamp.toString()), partValues(body, "recorded_at_ms"))
        audio.delete()
    }

    @Test
    fun noStampOmitsTheField() {
        // Pre-stamp clips must produce exactly the old wire format:
        // the server treats a missing recorded_at_ms as arrival order.
        val audio = File.createTempFile("clip", ".ogg").apply { writeBytes("AUDIO".toByteArray()) }
        val body = String(
            UploadWorker.buildMultipartBody("wearvoice-boundary", "clip-10", audio),
            Charsets.UTF_8,
        )
        assertFalse("recorded_at_ms" in body)
        audio.delete()
    }

    @Test
    fun binaryAudioBytesSurviveVerbatim() {
        val raw = ByteArray(256) { (it % 251 + 1).toByte() }
        val audio = File.createTempFile("clip", ".ogg").apply { writeBytes(raw) }
        val bytes = UploadWorker.buildMultipartBody("wearvoice-boundary", "clip-3", audio, 42L)
        val text = String(bytes, Charsets.ISO_8859_1)
        val fileHeader = text.indexOf("name=\"file\"")
        val headerEnd = text.indexOf("\r\n\r\n", fileHeader)
        val boundaryStart = text.lastIndexOf("--wearvoice-boundary")
        val payload = bytes.copyOfRange(headerEnd + 4, boundaryStart - 2)
        assertTrue("audio payload altered", payload.contentEquals(raw))
        audio.delete()
    }
}
