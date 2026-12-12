package com.baba.callvault.ui.common

import com.baba.callvault.data.calls.CallKind
import com.baba.callvault.data.calls.PhoneCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Where a recording without a number in its name gets one, for its contact photo. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ContactNumberSourcesTest {

    @Test
    fun `the parsed number wins and nothing else is asked`() {
        val asked = mutableListOf<String>()
        val n = ContactNumberSources.firstNumber("+972500000001", { asked += "sidecar"; "x" }, { asked += "log"; "y" })
        assertEquals("+972500000001", n)
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun `the sidecar comes before the call log, the call log last`() {
        assertEquals("s", ContactNumberSources.firstNumber(null, { "s" }, { "l" }))
        assertEquals("l", ContactNumberSources.firstNumber(" ", { null }, { "l" }))
        assertNull(ContactNumberSources.firstNumber(null, { " " }, { null }))
    }

    @Test
    fun `a source that throws is skipped`() {
        assertEquals("l", ContactNumberSources.firstNumber(null, { error("unreadable") }, { "l" }))
    }

    @Test
    fun `the details json gives call phone_number`() {
        assertEquals("+972500000002", ContactNumberSources.phoneNumberOf("""{"call":{"phone_number":"+972500000002"}}"""))
        assertNull(ContactNumberSources.phoneNumberOf("""{"call":{"phone_number":null}}"""))
        assertNull(ContactNumberSources.phoneNumberOf("""{"call":{}}"""))
        assertNull(ContactNumberSources.phoneNumberOf("not json"))
    }

    @Test
    fun `the call log row at the recording's time and direction gives the number`() {
        val t = 1_000_000_000L
        val calls = listOf(
            PhoneCall(t + 5_000, 60, CallKind.OUTGOING, number = "out"),
            PhoneCall(t + 20_000, 60, CallKind.INCOMING, number = "in"),
            PhoneCall(t + 1_000, 0, CallKind.MISSED, number = "missed"),
        )
        assertEquals("in", ContactNumberSources.callLogNumber(calls, t, incoming = true))
        assertEquals("out", ContactNumberSources.callLogNumber(calls, t, incoming = false))
        assertEquals("out", ContactNumberSources.callLogNumber(calls, t, incoming = null))
        assertNull(ContactNumberSources.callLogNumber(calls, t + 10 * 60_000L, incoming = true))
    }

    @Test
    fun `the details file sits beside a path-based document`() {
        assertEquals("primary:CallRecording/a b_in_x.json", ContactNumberSources.siblingJsonId("primary:CallRecording/a b_in_x.m4a"))
        assertNull(ContactNumberSources.siblingJsonId("msf:1234"))
    }
}
