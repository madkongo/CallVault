package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G04-A (BabApps #434): the recorder's one-line answer becomes three verdicts; no answer is never "no". */
class WdEvidenceTest {
    private val settings = setOf("com.android.settings")

    private fun parse(wire: String?, previous: String? = null, screenOffOrLocked: Boolean? = false) =
        WdEvidence.parse(wire, previous, screenOffOrLocked, settings)

    @Test
    fun `no answer, a blank answer or another version is absent, never no`() {
        for (w in listOf(null, "", "   ", "v2;focus=shade", "garbage")) assertTrue(w.toString(), parse(w).isAbsent)
    }

    @Test
    fun `a system log line about a network change is a network change`() {
        assertEquals(Probe.YES, parse("v1;adbmgr=net;bssid=na").networkChange)
    }

    @Test
    fun `a different access point since the last look is a roam, the same one is not`() {
        assertEquals(Probe.YES, parse("v1;bssid=bbbb;adbmgr=none", previous = "aaaa").networkChange)
        assertEquals(Probe.NO, parse("v1;bssid=aaaa;adbmgr=none", previous = "aaaa").networkChange)
        assertEquals("with nothing to compare it with, nothing is known", Probe.UNAVAILABLE, parse("v1;bssid=aaaa;adbmgr=none", previous = null).networkChange)
    }

    @Test
    fun `a foreign connect, process or Shizuku server is a third party`() {
        assertEquals(Probe.YES, parse("v1;tls=foreign;proc=none;shizuku=none").thirdParty)
        assertEquals(Probe.YES, parse("v1;tls=none;proc=foreign;shizuku=none").thirdParty)
        assertEquals(Probe.YES, parse("v1;tls=none;proc=none;shizuku=changed").thirdParty)
    }

    @Test
    fun `no third party is only known when every probe said none`() {
        assertEquals(Probe.NO, parse("v1;tls=none;proc=none;shizuku=none").thirdParty)
        assertEquals(Probe.UNAVAILABLE, parse("v1;tls=none;proc=na;shizuku=none").thirdParty)
    }

    @Test
    fun `the user is in front of Settings or the shade, with the screen on and unlocked`() {
        assertEquals(Probe.YES, parse("v1;focus=pkg:com.android.settings").userSurface)
        assertEquals(Probe.YES, parse("v1;focus=shade").userSurface)
        assertEquals(Probe.NO, parse("v1;focus=pkg:com.some.launcher").userSurface)
    }

    @Test
    fun `a screen that is off or locked is never the user, whatever the window says`() {
        assertEquals(Probe.NO, parse("v1;focus=pkg:com.android.settings", screenOffOrLocked = true).userSurface)
    }

    @Test
    fun `an unknown screen or an unreadable window is no answer`() {
        assertEquals(Probe.UNAVAILABLE, parse("v1;focus=pkg:com.android.settings", screenOffOrLocked = null).userSurface)
        assertEquals(Probe.UNAVAILABLE, parse("v1;focus=na").userSurface)
        assertEquals(Probe.UNAVAILABLE, parse("v1;adbmgr=none").userSurface)
    }

    @Test
    fun `the access point hash is read from the answer, never the raw value`() {
        assertEquals("abc123", WdEvidence.bssidHashOf("v1;bssid=abc123;focus=shade"))
        assertNull(WdEvidence.bssidHashOf("v1;bssid=na"))
        assertNull(WdEvidence.bssidHashOf(null))
    }
}
