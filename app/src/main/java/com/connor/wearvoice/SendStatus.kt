package com.connor.wearvoice

import androidx.work.WorkInfo

/**
 * Foreground verdict for one clip's upload work, derived purely from
 * that work's [WorkInfo] state. Kept separate from the UI so the
 * mapping is unit-testable.
 *
 * ENQUEUED/RUNNING (and "no work info yet", which happens in the brief
 * window right after enqueue) mean the upload is still in flight: the
 * status screen keeps showing Sending, however long the network path
 * takes. BLOCKED means WorkManager cannot run the work because its
 * network constraint is unmet: the clip is genuinely queued for a
 * network. FAILED is the worker's permanent rejection (a 4xx from the
 * server). CANCELLED never happens in practice (nothing cancels
 * the work); it is grouped with FAILED so the screen never claims
 * success for work that did not complete.
 */
enum class SendOutcome {
    IN_FLIGHT,
    SENT,
    QUEUED_OFFLINE,
    REJECTED,
}

fun sendOutcomeFor(workState: WorkInfo.State?): SendOutcome = when (workState) {
    WorkInfo.State.SUCCEEDED -> SendOutcome.SENT
    WorkInfo.State.BLOCKED -> SendOutcome.QUEUED_OFFLINE
    WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> SendOutcome.REJECTED
    WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, null -> SendOutcome.IN_FLIGHT
}
