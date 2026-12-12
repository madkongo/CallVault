package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every row of the W3-G12 §4.1 posting table, as the pure decision (the builder flags are in ErrorNoticeRunsTest). */
class NoticeFoldTest {

    private val day = NoticeFold.DAY_MS
    private val t0 = 1_000_000_000_000L
    private val notRecorded = NoticeCause.START_FAILED
    private val otherNotRecorded = NoticeCause.DAEMON_DIED
    private val partLost = NoticeCause.HANDOFF_ENDED

    private fun first(cause: NoticeCause = notRecorded, key: Long = 1L, at: Long = t0) = NoticeFold.decide(null, false, cause, key, at)

    @Test
    fun `no saved run - the first notice alerts and starts a run`() {
        val d = first()
        assertTrue(d.loud)
        assertEquals(FoldWhy.FIRST, d.why)
        assertEquals(1, d.next.count)
        assertEquals(t0, d.next.lastLoudAt[notRecorded])
    }

    @Test
    fun `a lost state alerts and starts a new run`() {
        val d = NoticeFold.decide(null, true, notRecorded, 1L, t0)
        assertTrue(d.loud)
        assertEquals(FoldWhy.STATE_LOST, d.why)
    }

    @Test
    fun `same call - silent update, the most severe cause is shown and the others are listed`() {
        val a = first(partLost).next
        val d = NoticeFold.decide(a, false, notRecorded, 1L, t0 + 5_000)
        assertFalse(d.loud)
        assertEquals(FoldWhy.SAME_CALL, d.why)
        assertEquals(notRecorded, d.next.shown)
        assertEquals(listOf(partLost), d.next.also)
        assertEquals("the run's own severity rises with it", notRecorded, d.next.cause)
        assertEquals("still one call", 1, d.next.count)
    }

    @Test
    fun `swiped - the next failure alerts and the mark is cleared`() {
        val a = first().next.copy(swiped = true, silentSinceLoud = 3)
        val d = NoticeFold.decide(a, false, notRecorded, 2L, t0 + 60_000)
        assertTrue(d.loud)
        assertEquals(FoldWhy.SWIPED, d.why)
        assertFalse(d.next.swiped)
        assertEquals(0, d.next.silentSinceLoud)
        assertEquals(t0 + 60_000, d.next.lastLoudAt[notRecorded])
    }

    @Test
    fun `new call with a higher severity alerts and starts a new run`() {
        val a = first(NoticeCause.WIFI_FAR_UNKNOWN).next
        val d = NoticeFold.decide(a, false, notRecorded, 2L, t0 + 1_000)
        assertTrue(d.loud)
        assertEquals(FoldWhy.SEVERITY_RISE, d.why)
        assertEquals(notRecorded, d.next.cause)
        assertEquals(1, d.next.count)
    }

    @Test
    fun `new call, another cause of the same severity that alerted under a day ago - silent and the run keeps its cause`() {
        val a = first(notRecorded).next.copy(lastLoudAt = mapOf(notRecorded to t0, otherNotRecorded to t0 + 1))
        val d = NoticeFold.decide(a, false, otherNotRecorded, 2L, t0 + 3_600_000)
        assertFalse(d.loud)
        assertEquals(FoldWhy.OTHER_CAUSE_RECENT, d.why)
        assertEquals(notRecorded, d.next.cause)
        assertEquals(2, d.next.count)
    }

    @Test
    fun `new call, another cause that has not alerted in a day - alerts and starts a new run`() {
        val a = first(notRecorded).next
        val d = NoticeFold.decide(a, false, otherNotRecorded, 2L, t0 + 1_000)
        assertTrue(d.loud)
        assertEquals(FoldWhy.OTHER_CAUSE_NEW, d.why)
        assertEquals(otherNotRecorded, d.next.cause)
    }

    @Test
    fun `alternating causes alert only for the first of each`() {
        var run = first(notRecorded, 1L).next
        val loud = ArrayList<Boolean>()
        loud += true
        listOf(otherNotRecorded, notRecorded, otherNotRecorded, notRecorded).forEachIndexed { i, cause ->
            val d = NoticeFold.decide(run, false, cause, (i + 2).toLong(), t0 + (i + 1) * 60_000L)
            loud += d.loud
            run = d.next
        }
        assertEquals(listOf(true, true, false, false, false), loud)
    }

    @Test
    fun `new call, same cause, under a day and fewer than five silent - silent, counted`() {
        val a = first().next
        val d = NoticeFold.decide(a, false, notRecorded, 2L, t0 + 60_000)
        assertFalse(d.loud)
        assertEquals(FoldWhy.SAME_CAUSE_QUIET, d.why)
        assertEquals(1, d.next.silentSinceLoud)
        assertEquals(2, d.next.count)
    }

    @Test
    fun `new call, same cause, five silent since the last loud one - a loud reminder`() {
        var run = first().next
        var last = FoldWhy.FIRST
        for (call in 2L..6L) {
            val d = NoticeFold.decide(run, false, notRecorded, call, t0 + call * 60_000)
            assertFalse("call $call", d.loud)
            run = d.next
        }
        assertEquals(5, run.silentSinceLoud)
        val d = NoticeFold.decide(run, false, notRecorded, 7L, t0 + 7 * 60_000)
        assertTrue(d.loud)
        last = d.why
        assertEquals(FoldWhy.SAME_CAUSE_FIFTH, last)
        assertEquals(0, d.next.silentSinceLoud)
    }

    @Test
    fun `new call, same cause, last alert a day or more ago - a loud reminder`() {
        val a = first().next
        val d = NoticeFold.decide(a, false, notRecorded, 2L, t0 + day)
        assertTrue(d.loud)
        assertEquals(FoldWhy.SAME_CAUSE_DAY, d.why)
    }

    @Test
    fun `no call key - every post is a new call`() {
        val a = NoticeFold.decide(null, false, notRecorded, null, t0).next
        val d = NoticeFold.decide(a, false, notRecorded, null, t0 + 1_000)
        assertFalse("not the same call", d.why == FoldWhy.SAME_CALL)
        assertEquals(2, d.next.count)
    }

    @Test
    fun `a first notice the call's budget silences is stored as silent - the next call's same cause alerts`() {
        val silenced = NoticeFold.decide(null, false, notRecorded, 1L, t0, budgetOpen = false)
        assertFalse(silenced.loud)
        assertEquals(FoldWhy.CALL_ALERTED, silenced.why)
        assertNull("nobody was told about this cause", silenced.next.lastLoudAt[notRecorded])

        val next = NoticeFold.decide(silenced.next, false, notRecorded, 2L, t0 + 60_000)
        assertTrue(next.loud)
    }

    @Test
    fun `a repeat the budget silences keeps its counters as a silent repeat and never marks an alert`() {
        val a = first().next
        val silenced = NoticeFold.decide(a, false, notRecorded, 2L, t0 + day, budgetOpen = false)
        assertFalse(silenced.loud)
        assertEquals(a.lastLoudAt, silenced.next.lastLoudAt)
        assertEquals(a.silentSinceLoud + 1, silenced.next.silentSinceLoud)
        assertEquals(2, silenced.next.count)
    }

    @Test
    fun `an open budget changes nothing`() {
        val a = first().next
        assertEquals(NoticeFold.decide(a, false, notRecorded, 2L, t0 + day), NoticeFold.decide(a, false, notRecorded, 2L, t0 + day, budgetOpen = true))
    }

    @Test
    fun `the stored form round-trips and anything damaged is a lost state`() {
        val run = first(partLost).next.copy(silentSinceLoud = 2, swiped = true, lastLoudAt = mapOf(partLost to 5L, notRecorded to 9L))
        assertEquals(run, NoticeFold.decode(NoticeFold.encode(run)))
        assertNull(NoticeFold.decode(null))
        assertNull(NoticeFold.decode(""))
        assertNull(NoticeFold.decode("v2|x"))
        assertNull(NoticeFold.decode(NoticeFold.encode(run).replace("START_FAILED", "NOT_A_CAUSE")))
        assertNull(NoticeFold.decode(NoticeFold.encode(run).replace("|1|", "|x|")))
        assertNull(NoticeFold.decode(NoticeFold.encode(run).replace("HANDOFF_ENDED=5", "HANDOFF_ENDED")))
    }

    @Test
    fun `the clearing table - a verified call clears everything, an unmeasured one only a not-recorded run`() {
        val verified = com.baba.callvault.data.health.CallOutcome.Verified
        val unmeasured = com.baba.callvault.data.health.CallOutcome.Unverified(com.baba.callvault.data.health.UnverifiedReason.NOT_MEASURED)
        val unfinalised = com.baba.callvault.data.health.CallOutcome.Unverified(com.baba.callvault.data.health.UnverifiedReason.FINISH_UNFINALISED)
        NoticeSeverity.entries.forEach { assertTrue(NoticeClearing.clears(verified, it)) }
        assertTrue(NoticeClearing.clears(unmeasured, NoticeSeverity.NOT_RECORDED))
        assertFalse(NoticeClearing.clears(unmeasured, NoticeSeverity.PART_LOST))
        assertFalse(NoticeClearing.clears(unmeasured, NoticeSeverity.UNVERIFIED))
        assertFalse(NoticeClearing.clears(unfinalised, NoticeSeverity.NOT_RECORDED))
        assertFalse(NoticeClearing.clears(com.baba.callvault.data.health.CallOutcome.NotConnected, NoticeSeverity.NOT_RECORDED))
    }
}
