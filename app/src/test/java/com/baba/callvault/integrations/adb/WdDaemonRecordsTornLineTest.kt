package com.baba.callvault.integrations.adb

import com.baba.callvault.server.WdWatchRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** R7-L3b: a write caught in the act (the copy's last line torn) is skipped, not a BREAK; damage anywhere else still counts. */
class WdDaemonRecordsTornLineTest {
    private fun rec(seq: Long) = WdWatchRecord(seq, 5, WdWatchRecord.Kind.HEARTBEAT, 1, 1_000L * seq, seq).encode()

    @Test
    fun `a torn last line of the newest file is skipped and not counted`() {
        val got = WdDaemonRecords.parseCopyLines(emptyList(), listOf(rec(1), rec(2), rec(3).take(20)))!!
        assertEquals(0, got.unparseable)
        assertEquals(true, got.tornTail)
        assertEquals(2L, got.lastSeq)
    }

    @Test
    fun `a bad line in the middle is still unparseable`() {
        val got = WdDaemonRecords.parseCopyLines(emptyList(), listOf(rec(1), "garbage", rec(3)))!!
        assertEquals(1, got.unparseable)
        assertEquals(false, got.tornTail)
    }

    @Test
    fun `a bad last line of the older file is still unparseable`() {
        val got = WdDaemonRecords.parseCopyLines(listOf(rec(1), rec(2).take(10)), listOf(rec(3)))!!
        assertEquals(1, got.unparseable)
    }

    @Test
    fun `nothing parseable is no source`() {
        assertNull(WdDaemonRecords.parseCopyLines(emptyList(), listOf("torn")))
    }
}
