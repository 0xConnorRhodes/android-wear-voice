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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClipStoreTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun clipFileRoundTripsThroughPendingList() {
        val clipId = ClipStore.newClipId()
        val file = ClipStore.fileFor(context, clipId)
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(ClipStore.pendingClipIds(context).contains(clipId))
        assertEquals(clipId, file.nameWithoutExtension)
        file.delete()
    }

    @Test
    fun recordedAtStampRoundTripsVerbatim() {
        val clipId = ClipStore.newClipId()
        val stamp = 1_764_000_000_123L
        ClipStore.stampRecordedAt(context, clipId, stamp)
        // Read back repeatedly, as the first upload attempt and every
        // retry do: the value must be the record-time stamp, unchanged.
        assertEquals(stamp, ClipStore.recordedAtMs(context, clipId))
        assertEquals(stamp, ClipStore.recordedAtMs(context, clipId))
        assertEquals("pending", ClipStore.recordedAtFile(context, clipId).parentFile?.name)
        ClipStore.recordedAtFile(context, clipId).delete()
    }

    @Test
    fun recordedAtMissingStampReadsNull() {
        // Clips recorded before stamps existed have no sidecar file;
        // their uploads omit recorded_at_ms and the server falls back
        // to arrival order.
        assertNull(ClipStore.recordedAtMs(context, ClipStore.newClipId()))
    }

    @Test
    fun pendingListIgnoresRecordedAtSidecars() {
        val clipId = ClipStore.newClipId()
        val file = ClipStore.fileFor(context, clipId)
        file.writeBytes(byteArrayOf(1))
        ClipStore.stampRecordedAt(context, clipId, 1_764_000_000_123L)
        assertEquals(listOf(clipId), ClipStore.pendingClipIds(context).filter { it == clipId })
        file.delete()
        ClipStore.recordedAtFile(context, clipId).delete()
    }

    @Test
    fun pendingDirIsUnderFilesDir() {
        val dir = ClipStore.pendingDir(context)
        assertTrue(dir.absolutePath.startsWith(context.filesDir.absolutePath))
        assertTrue(dir.isDirectory)
    }

    @Test
    fun clipIdsAreUnique() {
        val ids = (1..50).map { ClipStore.newClipId() }.toSet()
        assertEquals(50, ids.size)
    }
}
