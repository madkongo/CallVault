package com.baba.callvault.system.storage.repair

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RepairDebugFaultsTest {
    @get:Rule val tmp = TemporaryFolder()
    @After fun reset() { RepairDebugFaults.enabled = com.baba.callvault.BuildConfig.DEBUG }

    @Test
    fun `a one-shot fault fires once, a lasting one until removed, and none in a release build`() {
        val dir = tmp.newFolder("repair")
        RepairDebugFaults.enabled = true
        RepairDebugFaults.file(dir, RepairDebugFaults.Fault.REPAIR_CRASH_MID_COPY).createNewFile()
        RepairDebugFaults.file(dir, RepairDebugFaults.Fault.REPAIR_SLOW).createNewFile()
        assertTrue(RepairDebugFaults.take(dir, RepairDebugFaults.Fault.REPAIR_CRASH_MID_COPY))
        assertFalse(RepairDebugFaults.take(dir, RepairDebugFaults.Fault.REPAIR_CRASH_MID_COPY))
        assertTrue(RepairDebugFaults.take(dir, RepairDebugFaults.Fault.REPAIR_SLOW))
        assertTrue(RepairDebugFaults.take(dir, RepairDebugFaults.Fault.REPAIR_SLOW))
        RepairDebugFaults.enabled = false
        assertFalse(RepairDebugFaults.take(dir, RepairDebugFaults.Fault.REPAIR_SLOW))
    }
}
