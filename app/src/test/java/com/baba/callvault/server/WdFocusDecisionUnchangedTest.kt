package com.baba.callvault.server

import com.baba.callvault.integrations.adb.Probe
import com.baba.callvault.integrations.adb.WdDaemonRecords
import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #484 A2 round 2 (M2): whatever the hidden package-manager query does, the record's focus (the decision input) is what it was before A2. */
class WdFocusDecisionUnchangedTest {
    private val front = "com.android.settings"
    private val hash = WdWatchRecord.focusPackage(front)

    @Test
    fun `the record focus is the old hash, whatever the query answered`() {
        assertEquals(hash, WdFocusToken.of(front))
    }

    @Test
    fun `every verdict input is the pre-A2 one with the reflection failed`() {
        val record = WdWatchRecord(1, 1, WdWatchRecord.Kind.CHANGE, 0, 1_000L, 1_000L, focus = WdFocusToken.of(front))
        assertEquals(Probe.YES, WdDaemonRecords.evidenceOf(record, setOf(hash)).userSurface)
        assertEquals(Probe.NO, WdDaemonRecords.evidenceOf(record, setOf(WdWatchRecord.focusPackage("x.y"))).userSurface)
        assertEquals(Probe.UNAVAILABLE, WdDaemonRecords.evidenceOf(record, emptySet()).userSurface)
    }
}
