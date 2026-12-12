package com.baba.callvault.integrations.adb

import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G04-A (BabApps #434): the recorder's one-line answer becomes three verdicts; no answer is never "no"; what CallVault itself sent is never foreign. */
class WdEvidenceTest {
    private val settings = setOf("com.android.settings")
    private val ownKey = OwnAdbTraffic.hashOf("OWNKEYWORD")

    private fun parse(wire: String?, screenOffOrLocked: Boolean? = false, own: OwnAdbView = OwnAdbView.NONE) =
        WdEvidence.parse(wire, screenOffOrLocked, settings, own)

    private fun own(connectAtSec: Long? = null, cmdHash: String? = null, cmdAtSec: Long? = null) = OwnAdbView(
        ownKey,
        { at -> connectAtSec != null && kotlin.math.abs(connectAtSec * 1000 - at) <= OwnAdbTraffic.CONNECT_WINDOW_MS },
        { h, at -> cmdHash == h && cmdAtSec != null && kotlin.math.abs(cmdAtSec * 1000 - at) <= OwnAdbTraffic.COMMAND_WINDOW_MS },
    )

    @Test
    fun `no answer, a blank answer or an older version is absent, never no`() {
        for (w in listOf(null, "", "   ", "v1;focus=shade;proc=none", "garbage")) assertTrue(w.toString(), parse(w).isAbsent)
    }

    @Test
    fun `only the measured system-log line is a network change`() {
        assertEquals(Probe.YES, parse("v2;adbmgr=net").networkChange)
        assertEquals(Probe.NO, parse("v2;adbmgr=none").networkChange)
        assertEquals(Probe.UNAVAILABLE, parse("v2;adbmgr=na").networkChange)
        assertEquals("the access point is not evidence", Probe.UNAVAILABLE, parse("v2;bssid=abc").networkChange)
    }

    @Test
    fun `a connect with a key that is not ours is foreign, ours is not`() {
        val foreignKey = OwnAdbTraffic.hashOf("SOMEONEELSE")
        assertEquals(Probe.YES, parse("v2;conn=$foreignKey@100;cmd=none;proc=none;shizuku=none").thirdParty)
        assertEquals(Probe.NO, parse("v2;conn=$ownKey@100;cmd=none;proc=none;shizuku=none", own = own()).thirdParty)
    }

    @Test
    fun `a connect line with no key is ours only near one of our own connects`() {
        assertEquals(Probe.YES, parse("v2;conn=-@100;cmd=none;proc=none;shizuku=none", own = own()).thirdParty)
        assertEquals(Probe.NO, parse("v2;conn=-@100;cmd=none;proc=none;shizuku=none", own = own(connectAtSec = 95)).thirdParty)
        assertEquals("far from ours", Probe.YES, parse("v2;conn=-@100;cmd=none;proc=none;shizuku=none", own = own(connectAtSec = 200)).thirdParty)
    }

    @Test
    fun `a Wi-Fi command we did not send is foreign, one we sent is not`() {
        val h = OwnAdbTraffic.hashOf("settings put global adb_wifi_enabled 1")
        assertEquals(Probe.YES, parse("v2;conn=none;cmd=$h@100;proc=none;shizuku=none").thirdParty)
        assertEquals(Probe.NO, parse("v2;conn=none;cmd=$h@100;proc=none;shizuku=none", own = own(cmdHash = h, cmdAtSec = 99)).thirdParty)
        assertEquals("the same text long before is not this one", Probe.YES, parse("v2;conn=none;cmd=$h@100;proc=none;shizuku=none", own = own(cmdHash = h, cmdAtSec = 10)).thirdParty)
    }

    @Test
    fun `a foreign process or a new Shizuku server is a third party`() {
        assertEquals(Probe.YES, parse("v2;conn=none;cmd=none;proc=foreign;shizuku=none").thirdParty)
        assertEquals(Probe.YES, parse("v2;conn=none;cmd=none;proc=none;shizuku=changed").thirdParty)
    }

    @Test
    fun `no third party is only known when every probe said none`() {
        assertEquals(Probe.NO, parse("v2;conn=none;cmd=none;proc=none;shizuku=none").thirdParty)
        assertEquals(Probe.UNAVAILABLE, parse("v2;conn=none;cmd=na;proc=none;shizuku=none").thirdParty)
        assertEquals(Probe.UNAVAILABLE, parse("v2;adbmgr=none").thirdParty)
    }

    @Test
    fun `the user is in front of Settings or the shade, with the screen on and unlocked`() {
        assertEquals(Probe.YES, parse("v2;focus=pkg:com.android.settings").userSurface)
        assertEquals(Probe.YES, parse("v2;focus=shade").userSurface)
        assertEquals(Probe.NO, parse("v2;focus=pkg:com.some.launcher").userSurface)
    }

    @Test
    fun `an asleep or locked phone is never the user, whatever else the answer says`() {
        assertEquals(Probe.NO, parse("v2;focus=asleep").userSurface)
        assertEquals("awake and locked is not proof the user is away: a lock-screen tile may toggle it", Probe.UNAVAILABLE, parse("v2;focus=locked").userSurface)
        assertEquals(Probe.NO, parse("v2;focus=pkg:com.android.settings", screenOffOrLocked = true).userSurface)
    }

    @Test
    fun `an unknown screen or an unreadable window is no answer`() {
        assertEquals(Probe.UNAVAILABLE, parse("v2;focus=pkg:com.android.settings", screenOffOrLocked = null).userSurface)
        assertEquals(Probe.UNAVAILABLE, parse("v2;focus=na").userSurface)
        assertEquals(Probe.UNAVAILABLE, parse("v2;adbmgr=none").userSurface)
    }

    @Test
    fun `our own traffic record remembers connects and commands for a while and says what is ours`() {
        OwnAdbTraffic.forgetForTest()
        OwnAdbTraffic.noteConnect(wallMs = 1_000_000)
        OwnAdbTraffic.noteCommand("shell:settings put global adb_wifi_enabled 1", wallMs = 1_000_000)
        assertTrue(OwnAdbTraffic.isOwnConnectNear(1_005_000))
        assertFalse(OwnAdbTraffic.isOwnConnectNear(1_020_000))
        val h = OwnAdbTraffic.hashOf(OwnAdbTraffic.bodyOf("shell,v2,TERM=xterm-256color,raw:settings put global adb_wifi_enabled 1"))
        assertTrue("the v2 form the log shows is the same command", OwnAdbTraffic.isOwnCommand(h, 1_010_000))
        assertFalse(OwnAdbTraffic.isOwnCommand(h, 1_100_000))
        OwnAdbTraffic.forgetForTest()
    }

    @Test
    fun `our adb key is encoded as the Android RSA struct`() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pub = kp.public as RSAPublicKey
        val bytes = OwnAdbTraffic.androidRsaStruct(pub.modulus, pub.publicExponent.toInt())
        assertEquals(524, bytes.size)
        val bb = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(64, bb.getInt())
        val n0inv = bb.getInt().toLong() and 0xFFFFFFFFL
        val n0 = pub.modulus.mod(BigInteger.ONE.shiftLeft(32)).toLong()
        assertEquals("n0inv * n[0] = -1 mod 2^32", 0xFFFFFFFFL, (n0inv * n0) and 0xFFFFFFFFL)
        val mod = ByteArray(256) { bytes[8 + 255 - it] }
        assertEquals(pub.modulus, BigInteger(1, mod))
        assertEquals(65537, java.nio.ByteBuffer.wrap(bytes, 520, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt())
    }

    @Test
    fun `a key that is not 2048 bits gives no hash, not a wrong one`() {
        val small = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair().public as RSAPublicKey
        val ok = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public as RSAPublicKey
        org.junit.Assert.assertNull(OwnAdbTraffic.keyHashOf(small))
        org.junit.Assert.assertNotNull(OwnAdbTraffic.keyHashOf(ok))
    }

    @Test
    fun `when no package answers the developer-settings intent an app window is unknown, never "not Settings"`() {
        assertEquals(Probe.UNAVAILABLE, WdEvidence.parse("v2;focus=pkg:com.android.settings", false, emptySet()).userSurface)
        assertEquals(Probe.UNAVAILABLE, WdEvidence.parse("v2;focus=pkg:com.some.launcher", false, emptySet()).userSurface)
        assertEquals("the shade and a locked screen do not depend on it", Probe.YES, WdEvidence.parse("v2;focus=shade", false, emptySet()).userSurface)
        assertEquals(Probe.UNAVAILABLE, WdEvidence.parse("v2;focus=locked", false, emptySet()).userSurface)
        assertEquals(Probe.NO, WdEvidence.parse("v2;focus=asleep", false, emptySet()).userSurface)
    }

    @Test
    fun `our own adbd restart command is on record only for the tight window after it`() {
        OwnAdbTraffic.forgetForTest()
        OwnAdbTraffic.noteCommand("tcpip:5555", wallMs = 1_000_000)
        assertTrue(OwnAdbTraffic.restartCommandWithin(nowMs = 1_000_000 + 1_500))
        assertTrue(OwnAdbTraffic.restartCommandWithin(nowMs = 1_000_000 + OwnAdbTraffic.RESTART_WINDOW_MS))
        assertFalse("past the window timing alone proves nothing", OwnAdbTraffic.restartCommandWithin(nowMs = 1_000_000 + OwnAdbTraffic.RESTART_WINDOW_MS + 1))
        OwnAdbTraffic.forgetForTest()
        assertFalse("a command that is not a restart is not one", OwnAdbTraffic.run { noteCommand("shell:ls", wallMs = 1_000_000); restartCommandWithin(nowMs = 1_000_500) })
        OwnAdbTraffic.noteCommand("usb:", wallMs = 2_000_000)
        assertTrue(OwnAdbTraffic.restartCommandWithin(nowMs = 2_000_100))
        OwnAdbTraffic.forgetForTest()
    }
}
