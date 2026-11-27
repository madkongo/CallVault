package com.baba.callvault.system.storage.repair

import com.baba.callvault.guards.GuardKit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RepairDebugFaultsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `a one-shot fault fires once, a lasting one until removed`() {
        val dir = tmp.newFolder("repair")
        RepairDebugFaults.file(dir, RepairDebugFaults.Fault.REPAIR_CRASH_MID_COPY).createNewFile()
        RepairDebugFaults.file(dir, RepairDebugFaults.Fault.REPAIR_SLOW).createNewFile()
        assertTrue(RepairDebugFaults.armed(dir, RepairDebugFaults.Fault.REPAIR_CRASH_MID_COPY))
        assertFalse(RepairDebugFaults.armed(dir, RepairDebugFaults.Fault.REPAIR_CRASH_MID_COPY))
        assertTrue(RepairDebugFaults.armed(dir, RepairDebugFaults.Fault.REPAIR_SLOW))
        assertTrue(RepairDebugFaults.armed(dir, RepairDebugFaults.Fault.REPAIR_SLOW))
        assertFalse(RepairDebugFaults.armed(dir, RepairDebugFaults.Fault.REPAIR_FORCE_FAIL))
    }

    @Test
    fun `take is the debug gate over armed`() {
        val dir = tmp.newFolder("repair")
        RepairDebugFaults.file(dir, RepairDebugFaults.Fault.REPAIR_SLOW).createNewFile()
        assertEquals(com.baba.callvault.BuildConfig.DEBUG, RepairDebugFaults.take(dir, RepairDebugFaults.Fault.REPAIR_SLOW))
    }

    /**
     * Release builds must not carry the hooks: the gate is BuildConfig.DEBUG itself (a constant R8 folds), never a mutable flag,
     * and every call site tests it before take, so the killProcess and the sleep are removed with it.
     */
    @Test
    fun `every hook is gated on BuildConfig DEBUG directly`() {
        val self = File(GuardKit.mainRoot, "system/storage/repair/RepairDebugFaults.kt").readText()
        val selfCode = GuardKit.clean(self).masked
        assertTrue("take must be `BuildConfig.DEBUG && armed(...)`", Regex("""fun take\([^)]*\)\s*:\s*Boolean\s*=\s*com\.baba\.callvault\.BuildConfig\.DEBUG\s*&&""").containsMatchIn(selfCode))
        assertFalse("no mutable switch may stand in for BuildConfig.DEBUG", Regex("""\bvar\b""").containsMatchIn(selfCode))

        val calls = GuardKit.mainSources().filterNot { it.first.endsWith("RepairDebugFaults.kt") }.flatMap { (path, src) ->
            val masked = GuardKit.clean(src).masked
            Regex("""RepairDebugFaults\.take\(""").findAll(masked).map { path to masked.substring(maxOf(0, it.range.first - 40), it.range.first) }.toList()
        }
        assertEquals("the four device-run hooks", 4, calls.size)
        calls.forEach { (path, before) ->
            assertTrue("$path: RepairDebugFaults.take without `BuildConfig.DEBUG &&` right before it", Regex("""BuildConfig\.DEBUG\s*&&\s*$""").containsMatchIn(before))
        }
    }
}
