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

    @Test fun `failure cause names class and message`() {
        assertEquals("IOException: broken pipe", TraceText.failureCause(IOException("broken pipe")))
    }

    @Test fun `failure cause with no message and with no exception`() {
        assertEquals("IllegalStateException: (no message)", TraceText.failureCause(IllegalStateException()))
        assertEquals("returned false (no exception)", TraceText.failureCause(null))
    }

    @Test fun `failure cause is bounded`() {
        assertTrue(TraceText.failureCause(IOException("x".repeat(5_000))).length < 300)
    }

    @Test fun `read back formatting`() {
        assertEquals("adb_wifi_enabled read-back=0", TraceText.readBack(0))
        assertEquals("adb_wifi_enabled read-back=1", TraceText.readBack(1))
        assertEquals("adb_wifi_enabled read-back=unreadable", TraceText.readBack(null))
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

    @Test fun `failure cause scrubs addresses inside the message`() {
        val c = TraceText.failureCause(IOException("failed to connect to /192.168.0.7 (port 41234) after 8000ms"))
        assertEquals("IOException: failed to connect to /<ip:private> (port 41234) after 8000ms", c)
    }

    @Test fun `each address class gets its own marker`() {
        assertEquals("<ip:private> <ip:private> <ip:private>", TraceText.scrubHosts("10.1.2.3 172.20.0.9 192.168.43.1"))
        assertEquals("<ip:linklocal> <ip:cgnat> <ip:public>", TraceText.scrubHosts("169.254.10.20 100.64.3.4 8.8.8.8"))
        assertEquals("127.0.0.1 <ip:loopback> 0.0.0.0", TraceText.scrubHosts("127.0.0.1 127.0.0.2 0.0.0.0"))
        assertEquals("<ip:private> <ip:linklocal> <ip:public> ::1", TraceText.scrubHosts("fd12:3456::1 fe80::1 2a00:1450::200e ::1"))
    }

    @Test fun `the message is bounded before the address scrub runs, and no part of an address survives the cut`() {
        val long = "x".repeat(500) + " 192.168.1.2"
        assertEquals("IOException: " + "x".repeat(200), TraceText.failureCause(IOException(long)))
        val straddling = TraceText.failureCause(IOException("x".repeat(195) + "192.168.1.2"))
        assertFalse(straddling, straddling.contains("192.1"))
        // A huge message is bounded before any regex sees it.
        val huge = TraceText.failureCause(IOException("1.".repeat(500_000)))
        assertTrue(huge.length <= "IOException: ".length + 200)
    }

    @Test fun `with a clock that stands still, as in a Robolectric JVM, the gate's budget runs out, and the test reset refills it (round 4)`() {
        val gate = TraceGate(now = { 100L })
        repeat(TraceGate.DEFAULT_MAX_PER_WINDOW) { org.junit.Assert.assertTrue(gate.admit("key-" + ('a' + it))) }
        org.junit.Assert.assertFalse("the window never refills while the clock stands still", gate.admit("a new key-y"))
        gate.resetForTest()
        org.junit.Assert.assertTrue(gate.admit("a new key-y"))
    }
}
