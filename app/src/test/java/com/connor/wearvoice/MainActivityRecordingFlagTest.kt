package com.connor.wearvoice

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import java.io.File

/**
 * The recording-flag ownership regression (the v19 stuck-phase wear
 * test): MainActivity.recordingNow is one of the raise detector's
 * two "recording" gate inputs. The detector's own contract is pinned
 * in RaiseDetectorTest; these tests pin that the flag cannot outlive
 * the recorder that owns it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityRecordingFlagTest {

    @Test
    fun `activity destroyed mid-recording clears the flag and the orphan clip`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        try {
            val activity = controller.get()
            controller.create().start().resume()

            assertTrue(activity.startRecording { })
            assertTrue("recorder did not report running", MainActivity.recordingNow)
            // The shadow recorder writes no bytes; give the clip its
            // real on-disk shape so the destroy-time cleanup has
            // something to delete.
            val stamp = stampFile(activity)
            val clipFile = File(stamp.parent, stamp.nameWithoutExtension + ".ogg")
            clipFile.writeText("pretend opus")

            // The system destroys the activity while the recorder runs
            // (task removed, launcher swipe-away): no stopAndSend, no
            // discardRecording. This is the exact hole that welded the
            // recording gate shut until force-stop.
            controller.destroy()
            assertFalse(
                "recording flag survived the activity (the v19 stuck state)",
                MainActivity.recordingNow,
            )
            assertFalse("orphan clip file left in the pending dir", clipFile.exists())
            assertFalse("orphan stamp left in the pending dir", stamp.exists())
        } finally {
            // The flag is process-global state; never leak it to the
            // next test even when an assertion above fails.
            MainActivity.testingResetRecordingFlag()
        }
    }

    @Test
    fun `late raise UI finishes without starting its own recording`() {
        // The raise flow launched this activity, but its take already
        // ended while the launch was in flight (background-activity
        // launch latency). The activity must finish; it must never
        // open a second, silent recorder the user is not looking at.
        try {
            val context = ApplicationProvider.getApplicationContext<android.content.Context>()
            val intent = Intent(context, MainActivity::class.java)
                .putExtra("raise_recording", true)
            val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
            controller.create()
            assertTrue("late attach launch did not finish", controller.get().isFinishing)
            assertFalse(
                "late attach launch opened its own recorder",
                MainActivity.recordingNow,
            )
            controller.destroy()
        } finally {
            MainActivity.testingResetRecordingFlag()
        }
    }

    private fun stampFile(activity: MainActivity): File {
        val stamps = ClipStore.pendingDir(activity)
            .listFiles { f -> f.isFile && f.name.endsWith(".recorded_at") }
            ?: emptyArray()
        assertTrue("no clip stamp found after startRecording", stamps.isNotEmpty())
        return stamps.single()
    }
}
