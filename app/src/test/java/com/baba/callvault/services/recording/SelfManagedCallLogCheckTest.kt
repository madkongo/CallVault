package com.baba.callvault.services.recording

import com.baba.callvault.data.calls.CallKind
import com.baba.callvault.data.calls.PhoneCall
import org.junit.Assert.assertEquals
import org.junit.Test

class SelfManagedCallLogCheckTest {
    private val start = 10_000_000L
    private fun row(at: Long, durationS: Long = 60, kind: CallKind = CallKind.INCOMING) = PhoneCall(startedAt = at, durationSeconds = durationS, kind = kind)
    private val old = row(start - 5 * 86_400_000L)

    @Test
    fun `a row whose span covers the recording start is a carrier row`() {
        assertEquals(SelfManagedCallLogCheck.Row.PRESENT, SelfManagedCallLogCheck.rowFor(listOf(old, row(start - 30_000, 60)), start))
        assertEquals(SelfManagedCallLogCheck.Row.PRESENT, SelfManagedCallLogCheck.rowFor(listOf(row(start - 5_000, 0, CallKind.OUTGOING)), start))
    }

    @Test
    fun `a row that ended long before or began long after is not this call`() {
        assertEquals(SelfManagedCallLogCheck.Row.ABSENT, SelfManagedCallLogCheck.rowFor(listOf(old, row(start - 20 * 60_000L, 60)), start))
        assertEquals(SelfManagedCallLogCheck.Row.ABSENT, SelfManagedCallLogCheck.rowFor(listOf(old, row(start + 10 * 60_000L, 60)), start))
    }

    @Test
    fun `a nearby row that does not overlap, however close by the old tolerance, is absent`() {
        // The old +-120 s nearest match would have taken a call that ended 100 s before this one began.
        assertEquals(SelfManagedCallLogCheck.Row.ABSENT, SelfManagedCallLogCheck.rowFor(listOf(old, row(start - 400_000L, 60)), start))
    }

    @Test
    fun `an empty log, an unreadable log or an unknown start is unknown, never absent`() {
        assertEquals(SelfManagedCallLogCheck.Row.UNKNOWN, SelfManagedCallLogCheck.rowFor(emptyList(), start))
        assertEquals(SelfManagedCallLogCheck.Row.UNKNOWN, SelfManagedCallLogCheck.rowFor(null, start))
        assertEquals(SelfManagedCallLogCheck.Row.UNKNOWN, SelfManagedCallLogCheck.rowFor(listOf(old), null))
    }
}
