package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** N30: the user being heard wins over our recording. */
class MicYieldTest {

    private fun dump(vararg lines: String) = lines.joinToString("\n")

    private val whatsAppStart = "08-31 20:13:49:297 rec start riid:43847 uid:10394 session:54905 src:MIC not silenced pack:com.whatsapp"
    private val whatsAppSilenced = "08-31 20:13:50:100 rec update riid:43847 uid:10394 session:54905 src:MIC silenced pack:com.whatsapp"
    private val ourMic = "08-31 20:13:50:000 rec start riid:43900 uid:2000 session:54999 src:MIC not silenced pack:com.android.shell"

    // ---- the decision ----

    @Test
    fun `the yield is switched off by default`() {
        assertEquals(false, MicYield.YIELD_ENABLED)
    }

    @Test
    fun `with the yield on, the call app silenced after our re-take means we yield the mic`() {
        assertEquals(MicYield.Action.YIELD, MicYield.decide(callAppSilenced = true, yieldEnabled = true))
    }

    @Test
    fun `with the yield on, a call app not silenced or unknown leaves the re-take unchanged`() {
        assertEquals(MicYield.Action.KEEP, MicYield.decide(callAppSilenced = false, yieldEnabled = true))
        assertEquals(MicYield.Action.KEEP, MicYield.decide(callAppSilenced = null, yieldEnabled = true))
    }

    @Test
    fun `with the yield off, nothing ever changes the re-take behaviour`() {
        assertEquals(MicYield.Action.KEEP, MicYield.decide(callAppSilenced = true, yieldEnabled = false))
        assertEquals(MicYield.Action.KEEP, MicYield.decide(callAppSilenced = true))
    }

    // ---- reading the signal from the audio dump ----

    @Test
    fun `a silenced call app capture is read as silenced`() {
        val s = MicYield.callAppState(dump(whatsAppStart, ourMic, whatsAppSilenced), uid = 10394)
        assertEquals(true, s?.silenced)
        assertEquals("com.whatsapp", s?.pack)
        assertEquals("MIC", s?.source)
    }

    @Test
    fun `a call app capture that is not silenced is read as not silenced`() {
        assertEquals(false, MicYield.callAppState(dump(whatsAppStart, ourMic), uid = 10394)?.silenced)
    }

    @Test
    fun `only the latest event of a capture counts`() {
        val unsilenced = "08-31 20:13:52:000 rec update riid:43847 uid:10394 session:54905 src:MIC not silenced pack:com.whatsapp"
        assertEquals(false, MicYield.callAppState(dump(whatsAppStart, whatsAppSilenced, unsilenced), uid = 10394)?.silenced)
    }

    @Test
    fun `a stopped capture is not a live one`() {
        val stop = "08-31 20:13:55:296 rec stop riid:43847 uid:10394 session:54905 src:MIC silenced pack:com.whatsapp"
        assertNull(MicYield.callAppState(dump(whatsAppStart, whatsAppSilenced, stop), uid = 10394))
    }

    @Test
    fun `another uid's silenced capture is not the call app's`() {
        val other = "08-31 20:13:50:100 rec update riid:1 uid:10555 session:5 src:MIC silenced pack:com.other"
        assertNull(MicYield.callAppState(dump(whatsAppStart.replace("not silenced", "not silenced"), other), uid = 10999))
        assertEquals(false, MicYield.callAppState(dump(whatsAppStart, other), uid = 10394)?.silenced)
    }

    @Test
    fun `an empty or unrelated dump answers unknown`() {
        assertNull(MicYield.callAppState("", uid = 10394))
        assertNull(MicYield.callAppState("nothing here", uid = 10394))
    }

    @Test
    fun `our own shell capture is never the call app`() {
        assertNull(MicYield.callAppState(dump(ourMic), uid = 2000))
    }

    // ---- the evidence line carried to the app ----

    @Test
    fun `the evidence line round trips through the capture health text`() {
        val state = MicYield.ClientState("com.whatsapp", "MIC", true)
        val line = MicYield.evidenceLine(state, atMs = 12_345L, retakes = 3, checkMs = 220L)
        val health = "VoIP sync summary ... || $line"
        val found = MicYield.evidenceIn(health)
        assertNotNull(found)
        assertEquals("com.whatsapp", MicYield.packOf(found!!))
    }

    @Test
    fun `health text without the marker has no evidence`() {
        assertNull(MicYield.evidenceIn("VoIP sync: all fine"))
        assertNull(MicYield.evidenceIn(null))
        assertNull(MicYield.evidenceIn(""))
    }

    @Test
    fun `an observation line says it kept re-taking and a yield line says it yielded`() {
        val state = MicYield.ClientState("com.whatsapp", "MIC", true)
        val kept = MicYield.evidenceLine(state, 1L, 1, 1L)
        val yielded = MicYield.evidenceLine(state, 1L, 1, 1L, MicYield.Action.YIELD)
        assertEquals(false, MicYield.wasYielded(kept))
        assertEquals(true, MicYield.wasYielded(yielded))
    }

    // ---- audit #2: the evidence is detected and logged, the yield stays OFF (it would end the whole capture) ----

    private val ourSession = 54999
    private val earlyWhatsAppSilenced = "08-31 20:13:40:000 rec update riid:43847 uid:10394 session:54905 src:MIC silenced pack:com.whatsapp"

    @Test
    fun `a call app silenced event AFTER our own capture start (by our session id) is positive evidence`() {
        val s = MicYield.callAppState(dump(whatsAppStart, ourMic, whatsAppSilenced), uid = 10394, ourSession = ourSession)
        assertEquals(true, s?.silenced)
        assertEquals(true, s?.silencedAfterOurStart)
        assertEquals("43847", s?.riid)
        assertEquals(true, MicYield.isPositiveEvidence(s))
    }

    @Test
    fun `evidence never turns the yield on`() {
        val s = MicYield.callAppState(dump(whatsAppStart, ourMic, whatsAppSilenced), uid = 10394, ourSession = ourSession)
        assertEquals(MicYield.Action.KEEP, MicYield.decide(s?.silenced))
        assertEquals(false, MicYield.YIELD_ENABLED)
    }

    @Test
    fun `a silenced flag from BEFORE our start is not evidence`() {
        val s = MicYield.callAppState(dump(whatsAppStart, earlyWhatsAppSilenced, ourMic), uid = 10394, ourSession = ourSession)
        assertEquals(true, s?.silenced)
        assertEquals(false, MicYield.isPositiveEvidence(s))
    }

    @Test
    fun `our start is found by our record's session id, not by the shell uid`() {
        val otherShellRecorder = "08-31 20:13:49:900 rec start riid:1 uid:2000 session:777 src:MIC not silenced pack:com.android.shell"
        // A different shell recorder (another app, or a second host) started: not ours, so there is no ordering to our record.
        val s = MicYield.callAppState(dump(whatsAppStart, otherShellRecorder, whatsAppSilenced), uid = 10394, ourSession = ourSession)
        assertEquals(false, MicYield.isPositiveEvidence(s))
    }

    @Test
    fun `another uid starting the mic between our start and the silenced event spoils the evidence`() {
        val intruder = "08-31 20:13:50:050 rec start riid:5 uid:10777 session:888 src:MIC not silenced pack:com.other.recorder"
        val s = MicYield.callAppState(dump(whatsAppStart, ourMic, intruder, whatsAppSilenced), uid = 10394, ourSession = ourSession)
        assertEquals(true, s?.silenced)
        assertEquals(false, MicYield.isPositiveEvidence(s))
    }

    @Test
    fun `an unknown own session or our start missing from the dump gives no evidence`() {
        assertEquals(false, MicYield.isPositiveEvidence(MicYield.callAppState(dump(whatsAppStart, ourMic, whatsAppSilenced), uid = 10394)))
        assertEquals(false, MicYield.isPositiveEvidence(MicYield.callAppState(dump(whatsAppStart, whatsAppSilenced), uid = 10394, ourSession = ourSession)))
    }

    @Test
    fun `not silenced or unknown is not evidence`() {
        assertEquals(false, MicYield.isPositiveEvidence(MicYield.callAppState(dump(whatsAppStart, ourMic), uid = 10394, ourSession = ourSession)))
        assertEquals(false, MicYield.isPositiveEvidence(null))
    }

    @Test
    fun `a later re-take start moves the line, an older silenced event no longer counts`() {
        val secondOurs = "08-31 20:13:51:000 rec start riid:43901 uid:2000 session:54999 src:MIC not silenced pack:com.android.shell"
        val s = MicYield.callAppState(dump(whatsAppStart, ourMic, whatsAppSilenced, secondOurs), uid = 10394, ourSession = ourSession)
        assertEquals(false, MicYield.isPositiveEvidence(s))
    }

    @Test
    fun `the second dump must show the same capture still silenced`() {
        val first = MicYield.callAppState(dump(whatsAppStart, ourMic, whatsAppSilenced), uid = 10394, ourSession = ourSession)
        val again = MicYield.callAppState(dump(whatsAppStart, ourMic, whatsAppSilenced), uid = 10394, ourSession = ourSession)
        assertEquals(true, MicYield.confirmed(first, again))
        val recovered = MicYield.callAppState(
            dump(whatsAppStart, ourMic, whatsAppSilenced, "08-31 20:13:52:000 rec update riid:43847 uid:10394 session:54905 src:MIC not silenced pack:com.whatsapp"),
            uid = 10394, ourSession = ourSession,
        )
        assertEquals(false, MicYield.confirmed(first, recovered))
        val restarted = MicYield.callAppState(
            dump(whatsAppStart, ourMic, "08-31 20:13:53:000 rec start riid:99 uid:10394 session:54906 src:MIC silenced pack:com.whatsapp"),
            uid = 10394, ourSession = ourSession,
        )
        assertEquals("a different capture is not the same one", false, MicYield.confirmed(first, restarted))
        assertEquals(false, MicYield.confirmed(first, null))
    }

    @Test
    fun `the evidence line records the ordering and that the yield is off`() {
        val state = MicYield.ClientState("com.whatsapp", "MIC", true, silencedAfterOurStart = true)
        val line = MicYield.evidenceLine(state, 1L, 2, 3L)
        assertEquals(true, line.contains("silenced after our own capture start"))
        assertEquals(true, line.contains("yield is off"))
    }
}
