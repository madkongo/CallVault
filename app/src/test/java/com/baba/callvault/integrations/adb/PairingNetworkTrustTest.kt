/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.PairingNetworkTrust.Facts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * rf/g04-e2 round 2, security MEDIUM (trust): the hop (and its Wireless-debugging write) is judged on a network whose BSSID is readable and which
 * is not open. An unreadable BSSID is NOT trusted, and there is no fallback to the IPv4 addresses and routes.
 */
class PairingNetworkTrustTest {
    private val psk = 2

    @Test
    fun anUnreadableBssidIsNeverTrusted() {
        assertNull(PairingNetworkTrust.hashIfTrustable(Facts(null, psk)))
        assertNull(PairingNetworkTrust.hashIfTrustable(Facts("", psk)))
        assertNull("the platform's redaction value", PairingNetworkTrust.hashIfTrustable(Facts("02:00:00:00:00:00", psk)))
    }

    @Test
    fun anOpenOrUnknownNetworkIsNeverTrusted() {
        for (type in listOf(null, -1, 0, 6, 1)) {
            assertNull("security type $type", PairingNetworkTrust.hashIfTrustable(Facts("aa:bb:cc:dd:ee:01", type)))
        }
    }

    @Test
    fun aSecuredNetworkWithAReadableBssidHasAStableHashThatHoldsNoBssid() {
        for (type in listOf(2, 3, 4, 5, 9, 10, 11, 12, 13)) assertNotNull("security type $type", PairingNetworkTrust.hashIfTrustable(Facts("aa:bb:cc:dd:ee:01", type)))
        val a = PairingNetworkTrust.hashIfTrustable(Facts("aa:bb:cc:dd:ee:01", psk))
        assertEquals(a, PairingNetworkTrust.hashIfTrustable(Facts("aa:bb:cc:dd:ee:01", psk)))
        assertNotEquals(a, PairingNetworkTrust.hashIfTrustable(Facts("aa:bb:cc:dd:ee:02", psk)))
        assertFalse(a!!.contains("aa:bb"))
    }

    @Test
    fun theHashIsTheSameOneTheTrustStoreKeepsForThatBssid() {
        // The probe stores RefusalLatchStore.hashOf(bssid); the hop must look up the same key or no network could ever be trusted.
        assertEquals(RefusalLatchStore.hashOf("aa:bb:cc:dd:ee:01"), PairingNetworkTrust.hashIfTrustable(Facts("aa:bb:cc:dd:ee:01", psk)))
    }

    // ---- round 2b: the signal is read as the shell over the connection we hold (cmd wifi status + Android's own trusted list) ----

    /** `cmd wifi status` on the OP9 (OxygenOS 14), 2026-10-21, as WirelessDebuggingApprovalTest keeps it. */
    private fun status(bssid: String = "b0:a7:b9:4c:70:29", security: Int = 2) =
        "Wifi is enabled\nWifi is connected to \"Home-5G\"\nWifiInfo: SSID: \"Home-5G\", BSSID: $bssid, MAC: b2:a0:07:e6:23:2f, IP: /192.168.1.199, Security type: $security, Supplicant state: COMPLETED\n"

    private fun dump(vararg bssids: String) =
        "ADB MANAGER STATE (dumpsys adb):\n  debugging_manager={\n    keystore=<keyStore version=\"1\">" + bssids.joinToString("") { "<wifiAP bssid=\"$it\" />" } + "</keyStore>\n  }\n"

    @Test
    fun aNetworkAndroidItselfTrustsForWirelessDebuggingIsTrusted() {
        assertEquals(PairingNetworkTrust.Verdict.TRUSTED, PairingNetworkTrust.judge(status(), dump("aa:bb:cc:dd:ee:01", "b0:a7:b9:4c:70:29")))
    }

    @Test
    fun aNetworkAndroidDoesNotListIsNotTrusted() {
        assertEquals(PairingNetworkTrust.Verdict.NOT_IN_ANDROID_LIST, PairingNetworkTrust.judge(status(), dump("aa:bb:cc:dd:ee:01")))
        assertEquals("an empty list trusts nothing", PairingNetworkTrust.Verdict.NOT_IN_ANDROID_LIST, PairingNetworkTrust.judge(status(), dump()))
    }

    @Test
    fun anOpenNetworkIsNotTrustedEvenWhenAndroidListsIt() {
        for (type in listOf(0, 1, 6, -1)) {
            assertEquals("type $type", PairingNetworkTrust.Verdict.OPEN_OR_UNKNOWN_SECURITY, PairingNetworkTrust.judge(status(security = type), dump("b0:a7:b9:4c:70:29")))
        }
    }

    @Test
    fun aRedactedOrMissingBssidIsNotTrusted() {
        assertEquals(PairingNetworkTrust.Verdict.NO_BSSID, PairingNetworkTrust.judge(status(bssid = "02:00:00:00:00:00"), dump("02:00:00:00:00:00")))
        assertEquals(PairingNetworkTrust.Verdict.NO_BSSID, PairingNetworkTrust.judge("Wifi is disabled\n", dump("b0:a7:b9:4c:70:29")))
    }

    @Test
    fun anUnreadableAnswerIsNotTrusted() {
        assertEquals(PairingNetworkTrust.Verdict.UNREADABLE, PairingNetworkTrust.judge(null, dump("b0:a7:b9:4c:70:29")))
        assertEquals(PairingNetworkTrust.Verdict.UNREADABLE, PairingNetworkTrust.judge(status(), null))
        assertEquals(PairingNetworkTrust.Verdict.UNREADABLE, PairingNetworkTrust.judge(status(), "not an adb dump"))
    }

    // ---- the hop asks it before it fires, and not for a listener that already exists ----

    private fun hop(via: PairingHop.Via, setup: ScriptSteps.() -> Unit): Triple<PairingHop.Outcome, ScriptSteps, MemClock> {
        val clock = MemClock()
        val steps = ScriptSteps(clock).apply { truth = ArrayDeque(listOf(PairingRead.Found(1_000_300L))); setup() }
        val out = kotlinx.coroutines.runBlocking { PairingHop.run(via, PairingRead.Found(100L), steps, clock) }
        return Triple(out, steps, clock)
    }

    @Test
    fun anUntrustedNetworkOpensNoListenerAndSaysWhyWithoutNamingIt() {
        for (v in PairingNetworkTrust.Verdict.values().filter { it != PairingNetworkTrust.Verdict.TRUSTED }) {
            val (out, s, clock) = hop(PairingHop.Via.CALL_END) { net = v }
            assertEquals(PairingHop.Outcome.Skipped(PairingRefreshPolicy.Verdict.NETWORK), out)
            assertFalse("no tcpip on $v", s.calls.contains("fire"))
            assertEquals(HopStage.NONE, clock.mk.stage)
            assertTrue("the line says why: ${s.said}", s.said.any { it.contains("no listener") })
        }
    }

    @Test
    fun anUntrustedNetworkOnTheAlarmStillPutsTheSwitchBack() {
        val (_, s, _) = hop(PairingHop.Via.ALARM) { net = PairingNetworkTrust.Verdict.UNREADABLE; truth = ArrayDeque(listOf(PairingRead.Found(1L))) }
        assertTrue(s.calls.contains("release-wd"))
        assertFalse(s.calls.contains("fire"))
    }

    @Test
    fun aTrustedNetworkFiresAsBefore() {
        val (_, s, _) = hop(PairingHop.Via.CALL_END) {}
        assertTrue(s.calls.contains("fire"))
    }

    @Test
    fun anExistingListenerNeedsNoNetworkJudgement() {
        val (_, s, _) = hop(PairingHop.Via.CALL_END) { foreign = true; net = PairingNetworkTrust.Verdict.NO_BSSID }
        assertEquals(0, s.netAsked)
    }
}
