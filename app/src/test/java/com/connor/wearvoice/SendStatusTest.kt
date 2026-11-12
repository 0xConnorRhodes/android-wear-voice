package com.connor.wearvoice

import androidx.work.WorkInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class SendStatusTest {

    @Test
    fun enqueuedIsInFlight() {
        assertEquals(SendOutcome.IN_FLIGHT, sendOutcomeFor(WorkInfo.State.ENQUEUED))
    }

    @Test
    fun runningIsInFlight() {
        assertEquals(SendOutcome.IN_FLIGHT, sendOutcomeFor(WorkInfo.State.RUNNING))
    }

    @Test
    fun missingWorkInfoIsInFlight() {
        // Right after enqueue there is a brief window with no WorkInfo
        // for the clip's tag yet; that must not read as a verdict.
        assertEquals(SendOutcome.IN_FLIGHT, sendOutcomeFor(null))
    }

    @Test
    fun blockedIsQueuedOffline() {
        assertEquals(SendOutcome.QUEUED_OFFLINE, sendOutcomeFor(WorkInfo.State.BLOCKED))
    }

    @Test
    fun succeededIsSent() {
        assertEquals(SendOutcome.SENT, sendOutcomeFor(WorkInfo.State.SUCCEEDED))
    }

    @Test
    fun failedIsRejected() {
        assertEquals(SendOutcome.REJECTED, sendOutcomeFor(WorkInfo.State.FAILED))
    }

    @Test
    fun cancelledIsRejected() {
        assertEquals(SendOutcome.REJECTED, sendOutcomeFor(WorkInfo.State.CANCELLED))
    }
}
