package com.baba.callvault.system.storage

import com.baba.callvault.system.storage.repair.RepairState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Decision 2026-11-27: raws kept for the user never count toward the cap that can refuse a new call. */
class WaitingKeptForUserTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `kept raws are outside the waiting cap, so a new call is admitted however large they are`() {
        val dir = tmp.newFolder("waiting")
        fun raw(n: Int, state: String?) = java.io.File(dir, "rec_wait_$n.tmp").apply {
            writeBytes(ByteArray(10))
            WaitingNote.write(this, WaitingNote(StagingNote("none", "c$n.m4a", "audio/mp4a-latm", 1L), null), durable = false)
            if (state != null) RepairState.update(this, mapOf(RepairState.KEY to state))
        }
        val waiting = raw(1, null)
        val pending = raw(2, RepairState.PENDING)
        val kept = listOf(raw(3, "failed:DECODE"), raw(4, RepairState.UNVERIFIED), raw(5, RepairState.PARTIAL), raw(6, RepairState.SAVED_RAW))
        val all = listOf(waiting, pending) + kept
        assertEquals(listOf(waiting, pending), WaitingRecordings.waitingToSave(all))
        // Even if the kept raws were 50 GiB, only the calls waiting to be saved meet the cap.
        val keptBytes = 50L * 1024 * 1024 * 1024
        val counted = WaitingRecordings.waitingToSave(all).sumOf { it.length() }
        assertEquals(WaitingPolicy.Admission.OK, WaitingPolicy.admit(counted, freeBytes = Long.MAX_VALUE))
        assertEquals(WaitingPolicy.Admission.FULL, WaitingPolicy.admit(counted + keptBytes, freeBytes = Long.MAX_VALUE))
    }
}
