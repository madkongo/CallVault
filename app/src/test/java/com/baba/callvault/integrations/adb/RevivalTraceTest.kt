package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.LogRedaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RevivalTraceTest {

    @Test fun `a line identical to the previous one is skipped`() {
        val gate = TraceGate(now = { 0L })
        assertTrue(gate.admit("a"))
        assertFalse(gate.admit("a"))
        assertTrue(gate.admit("b"))
        assertTrue(gate.admit("a"))
    }

    @Test fun `a flood of different lines is capped per window then resumes`() {
        var t = 0L
        val gate = TraceGate(now = { t }, maxPerWindow = 3, windowMs = 1_000)
        assertTrue(gate.admit("a"))
        assertTrue(gate.admit("b"))
        assertTrue(gate.admit("c"))
        assertFalse(gate.admit("d"))
        t = 1_001
        assertTrue(gate.admit("e"))
    }

    @Test fun `an always line bypasses dedupe and the cap`() {
        val gate = TraceGate(now = { 0L }, maxPerWindow = 1)
        assertTrue(gate.admit("x"))
        assertTrue(gate.admit("x", always = true))
        assertTrue(gate.admit("x", always = true))
    }

    // F0c (design W3-G12B2 §1.3, S4): a failure reads as its class and place or errno, never its message.
    @Test fun `failure cause names class and place, not the message`() {
        val cause = TraceText.failureCause(IllegalStateException("broken pipe")).toString()
        assertTrue(cause, cause.startsWith("IllegalStateException (at "))
        assertFalse(cause, cause.contains("broken pipe"))
        assertEquals("IOException (errno 32 EPIPE)", TraceText.failureCause(IOException("write failed: EPIPE (Broken pipe)")).toString())
    }

    @Test fun `failure cause with no message and with no exception`() {
        assertTrue(TraceText.failureCause(IllegalStateException()).toString().startsWith("IllegalStateException (at "))
        assertEquals("returned false (no exception)", TraceText.failureCause(null).toString())
    }

    @Test fun `failure cause is bounded`() {
        assertTrue(TraceText.failureCause(IOException("x".repeat(5_000))).toString().length < 300)
    }

    @Test fun `read back formatting`() {
        assertEquals("adb_wifi_enabled read-back=0", TraceText.readBack(0).toString())
        assertEquals("adb_wifi_enabled read-back=1", TraceText.readBack(1).toString())
        assertEquals("adb_wifi_enabled read-back=unreadable", TraceText.readBack(null).toString())
    }

    @Test fun `raw property shows empty distinctly`() {
        assertEquals("(empty)", TraceText.raw(""))
        assertEquals("restarting", TraceText.raw(" restarting "))
    }

    @Test fun `down period writes once then again after recovery`() {
        val g = OncePerDownPeriod()
        assertFalse(g.shouldWrite(down = false))
        assertTrue(g.shouldWrite(down = true))
        assertFalse(g.shouldWrite(down = true))
        assertFalse(g.shouldWrite(down = false))
        assertTrue(g.shouldWrite(down = true))
    }

    @Test fun `numbers in trace lines survive redaction`() {
        val lines = listOf(
            "cycle start: reason=\"x\"; stoppedFor=1234567ms, port 37215",
            "connect :41234 did not complete within 8000ms",
            "waited 300000ms; port=45678 adb_wifi_enabled read-back=0",
        )
        for (l in lines) assertEquals(l, LogRedaction.redact(l, "salt"))
    }

    @Test fun `once log says yes once per key and stays bounded`() {
        val once = OnceLog(maxKeys = 2)
        assertTrue(once.firstTime("a"))
        assertFalse(once.firstTime("a"))
        assertTrue(once.firstTime("b"))
        assertTrue(once.firstTime("c")) // evicts a
        assertTrue(once.firstTime("a"))
    }

    @Test fun `two back-off vetoes with different countdowns dedupe to one line`() {
        val gate = TraceGate(now = { 0L })
        assertTrue(gate.admit("veto-backoff:the last cycle was recently, next one allowed in 118s"))
        assertFalse(gate.admit("veto-backoff:the last cycle was recently, next one allowed in 87s"))
    }

    @Test fun `always lines are bounded too`() {
        val gate = TraceGate(now = { 0L })
        repeat(TraceGate.ALWAYS_MAX_PER_WINDOW) { assertTrue(gate.admit("c", always = true)) }
        assertFalse(gate.admit("c", always = true))
    }

    @Test fun `lan ipv4 is replaced, loopback and port kept`() {
        assertEquals("Wireless debugging <ip:private>:37215 failed", TraceText.scrubHosts("Wireless debugging 192.168.1.23:37215 failed"))
        assertEquals("connect 127.0.0.1:5555", TraceText.scrubHosts("connect 127.0.0.1:5555"))
    }

    @Test fun `ipv6 is replaced, loopback and clock times kept`() {
        assertEquals("to <ip:linklocal> port 5", TraceText.scrubHosts("to fe80::1c2:3dff:fe4a:5b6c port 5"))
        assertEquals("to <ip:public>", TraceText.scrubHosts("to 2001:db8:0:0:0:0:0:1"))
        assertEquals("via ::1", TraceText.scrubHosts("via ::1"))
        assertEquals("at 12:34:56", TraceText.scrubHosts("at 12:34:56"))
    }

    @Test fun `failure cause carries no address of the message`() {
        val c = TraceText.failureCause(IOException("failed to connect to /192.168.0.7 (port 41234) after 8000ms")).toString()
        assertEquals("IOException", c)
        assertFalse(c, c.contains("192.168") || c.contains("41234"))
    }

    @Test fun `each address class gets its own marker`() {
        assertEquals("<ip:private> <ip:private> <ip:private>", TraceText.scrubHosts("10.1.2.3 172.20.0.9 192.168.43.1"))
        assertEquals("<ip:linklocal> <ip:cgnat> <ip:public>", TraceText.scrubHosts("169.254.10.20 100.64.3.4 8.8.8.8"))
        assertEquals("127.0.0.1 <ip:loopback> 0.0.0.0", TraceText.scrubHosts("127.0.0.1 127.0.0.2 0.0.0.0"))
        assertEquals("<ip:private> <ip:linklocal> <ip:public> ::1", TraceText.scrubHosts("fd12:3456::1 fe80::1 2a00:1450::200e ::1"))
    }

    @Test fun `no part of an address survives, however long or cut the message`() {
        val long = "x".repeat(500) + " 192.168.1.2"
        assertEquals("IOException", TraceText.failureCause(IOException(long)).toString())
        val straddling = TraceText.failureCause(IOException("x".repeat(195) + "192.168.1.2")).toString()
        assertFalse(straddling, straddling.contains("192.1"))
        // A huge message is read only for an errno name (bounded chain), never printed.
        val huge = TraceText.failureCause(IOException("1.".repeat(500_000))).toString()
        assertTrue(huge.length <= "IOException".length + 40)
    }

    @Test fun `with a clock that stands still, as in a Robolectric JVM, the gate's budget runs out, and the test reset refills it (round 4)`() {
        val gate = TraceGate(now = { 100L })
        repeat(TraceGate.DEFAULT_MAX_PER_WINDOW) { org.junit.Assert.assertTrue(gate.admit("key-" + ('a' + it))) }
        org.junit.Assert.assertFalse("the window never refills while the clock stands still", gate.admit("a new key-y"))
        gate.resetForTest()
        org.junit.Assert.assertTrue(gate.admit("a new key-y"))
    }
}
