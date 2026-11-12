package com.connor.wearvoice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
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
