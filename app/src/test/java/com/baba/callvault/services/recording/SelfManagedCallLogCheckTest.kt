package com.baba.callvault.services.recording

import com.baba.callvault.data.calls.CallKind
import com.baba.callvault.data.calls.PhoneCall
import com.baba.callvault.data.calls.PhoneCallMatch
import org.junit.Assert.assertEquals
import org.junit.Test

class SelfManagedCallLogCheckTest {
    private val start = 1_000_000L
    private fun row(at: Long, kind: CallKind = CallKind.INCOMING) = PhoneCall(startedAt = at, durationSeconds = 30, kind = kind)

    @Test
    fun `a row inside the match tolerance is a carrier row`() {
        assertEquals(SelfManagedCallLogCheck.Row.PRESENT, SelfManagedCallLogCheck.rowFor(listOf(row(start + 10_000)), start))
        assertEquals(SelfManagedCallLogCheck.Row.PRESENT, SelfManagedCallLogCheck.rowFor(listOf(row(start - PhoneCallMatch.TOLERANCE_MS, CallKind.OUTGOING)), start))
    }

    @Test
    fun `no row near the start is absent`() {
        assertEquals(SelfManagedCallLogCheck.Row.ABSENT, SelfManagedCallLogCheck.rowFor(emptyList(), start))
        assertEquals(SelfManagedCallLogCheck.Row.ABSENT, SelfManagedCallLogCheck.rowFor(listOf(row(start + PhoneCallMatch.TOLERANCE_MS + 1)), start))
    }

    @Test
    fun `an unreadable log or an unknown start is unknown, never absent`() {
        assertEquals(SelfManagedCallLogCheck.Row.UNKNOWN, SelfManagedCallLogCheck.rowFor(null, start))
        assertEquals(SelfManagedCallLogCheck.Row.UNKNOWN, SelfManagedCallLogCheck.rowFor(emptyList(), null))
    }
}
