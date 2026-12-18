package com.connor.wearvoice

import java.io.File
import java.io.RandomAccessFile

/**
 * Streaming 16-bit PCM WAV writer for raise-to-talk clips. The
 * recording starts from an in-memory pre-speech buffer whose length is
 * only known after the stream ends, so the 44-byte header is written
 * with placeholder sizes and fixed up on finalize. Format: 16 kHz mono
 * PCM, the most widely accepted container for transcription services
 * (the OGG/Opus container came from the same constraint on the
 * MediaRecorder path; MediaRecorder cannot be handed pre-speech PCM,
 * so the raise path records PCM itself).
 *
 * Chunk cadence is whatever the recorder loop produces (20 ms nominal);
 * finalize pads nothing and fails loudly on a mid-chunk kill, which
 * the queue then treats like any other short clip: never uploaded.
 */
class WavClipWriter(
    private val file: File,
    private val sampleRate: Int = 16_000,
    private val channels: Int = 1,
) {
    private val bitsPerSample = 16
    private var raf: RandomAccessFile? = null
    private var dataBytes = 0L
    var finalized = false
        private set

    fun open() {
        raf = RandomAccessFile(file, "rw").apply {
            setLength(0)
            write(header(dataBytes.toInt()))
        }
    }

    /** Appends one PCM chunk (16-bit little-endian host order). */
    fun append(chunk: ShortArray, count: Int = chunk.size) {
        check(!finalized) { "append after finalize" }
        val raf = this.raf ?: throw IllegalStateException("open() first")
        val bytes = count * 2
        val buf = ByteArray(bytes)
        var b = 0
        for (i in 0 until count) {
            val v = chunk[i].toInt()
            buf[b++] = (v and 0xff).toByte()
            buf[b++] = ((v shr 8) and 0xff).toByte()
        }
        raf.write(buf)
        dataBytes += bytes
    }

    /** Rewinds the size fields and closes the file. */
    fun finalizeClip() {
        val raf = this.raf ?: throw IllegalStateException("open() first")
        raf.seek(0)
        raf.write(header(dataBytes.toInt()))
        raf.close()
        this.raf = null
        finalized = true
    }

    fun abort() {
        try {
            raf?.close()
        } catch (_: Exception) {
        }
        raf = null
        finalized = true
        file.delete()
    }

    private fun header(dataLen: Int): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        return java.io.ByteArrayOutputStream(44).let { out ->
            out.write("RIFF".toByteArray(Charsets.US_ASCII))
            out.writeLe(36 + dataLen)
            out.write("WAVE".toByteArray(Charsets.US_ASCII))
            out.write("fmt ".toByteArray(Charsets.US_ASCII))
            out.writeLe(16) // PCM chunk size
            out.writeLe16(1)  // PCM format
            out.writeLe16(channels)
            out.writeLe(sampleRate)
            out.writeLe(byteRate)
            out.writeLe16(blockAlign)
            out.writeLe16(bitsPerSample)
            out.write("data".toByteArray(Charsets.US_ASCII))
            out.writeLe(dataLen)
            out.toByteArray()
        }
    }

    private fun java.io.ByteArrayOutputStream.writeLe(v: Int) {
        write(v and 0xff)
        write((v shr 8) and 0xff)
        write((v shr 16) and 0xff)
        write((v shr 24) and 0xff)
    }

    private fun java.io.ByteArrayOutputStream.writeLe16(v: Int) {
        write(v and 0xff)
        write((v shr 8) and 0xff)
    }
}
