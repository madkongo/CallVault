package com.baba.callvault.system.storage.repair

import java.io.File

/** What [CutOffRepairWorker.enqueue] writes, without WorkManager: the on-disk pending mark, only when the raw has no state yet. */
object CutOffRepairWorkerQueueForTest {
    fun mark(raw: File): String? {
        val state = RepairState.state(raw)
        if (state == null && RepairState.update(raw, mapOf(RepairState.KEY to RepairState.PENDING))) return RepairState.PENDING
        return state
    }
}
