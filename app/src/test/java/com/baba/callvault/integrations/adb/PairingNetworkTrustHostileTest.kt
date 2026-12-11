/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.PairingNetworkTrust.Facts
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * rf/g04-e2 round 3, security R2: the SSID is chosen by whoever runs the access point and sits in the same line as the BSSID and the security
 * type. A hostile SSID must never forge either, and OSEN (online sign-up, an open network) is not authenticated. Plus general LOW L1.
 */
class PairingNetworkTrustHostileTest {
    private val home = "b0:a7:b9:4c:70:29"
    private val evil = "11:22:33:44:55:66"

    private fun dump(vararg b: String) =
        "ADB MANAGER STATE (dumpsys adb):\n  debugging_manager={\n    keystore=<keyStore version=\"1\">" + b.joinToString("") { "<wifiAP bssid=\"$it\" />" } + "</keyStore>\n  }\n"

    private fun wifiInfo(ssid: String, bssid: String, type: Int) =
        "Wifi is enabled\nWifi is connected to \"x\"\nWifiInfo: SSID: \"$ssid\", BSSID: $bssid, MAC: 02:00:00:00:00:00, IP: /10.0.0.2, Security type: $type, Supplicant state: COMPLETED\n"

    @Test
    fun anSsidThatCarriesAHomeBssidAndASecuredTypeCannotMakeAnOpenAccessPointTrusted() {
        // The phone is on an OPEN access point (type 0, BSSID evil) whose name is built to look like the user's trusted home network.
        val status = wifiInfo("x\", BSSID: $home, Security type: 2, ", evil, 0)
        assertNotEquals(PairingNetworkTrust.Verdict.TRUSTED, PairingNetworkTrust.judge(status, dump(home)))
    }

    @Test
    fun anSsidThatCarriesOnlyASecurityTypeCannotMakeAnOpenNetworkLookSecured() {
        val status = wifiInfo("Security type: 2", evil, 0)
        assertNotEquals(PairingNetworkTrust.Verdict.TRUSTED, PairingNetworkTrust.judge(status, dump(evil)))
    }

    @Test
    fun anSsidWithBssidTextThatIsNotAnAddressIsStillRefused() {
        val status = wifiInfo("a, BSSID: zz", evil, 2)
        assertNotEquals(PairingNetworkTrust.Verdict.TRUSTED, PairingNetworkTrust.judge(status, dump(evil)))
    }

    @Test
    fun theFactsOfAnAmbiguousStatusAreNone() {
        val f = PairingNetworkTrust.factsOf(wifiInfo("x\", BSSID: $home, Security type: 2, ", evil, 0))
        assertNull(f.bssid)
        assertNull(f.securityType)
    }

    @Test
    fun anHonestStatusIsStillTrustedAndReadsItsOwnFields() {
        assertEquals(PairingNetworkTrust.Verdict.TRUSTED, PairingNetworkTrust.judge(wifiInfo("Home-5G", home, 2), dump(home)))
        assertEquals(Facts(home, 2), PairingNetworkTrust.factsOf(wifiInfo("Home-5G", home, 2)))
    }

    @Test
    fun anOnlineSignUpNetworkIsNotAuthenticated() {
        assertNull("OSEN (10)", PairingNetworkTrust.hashIfTrustable(Facts(evil, 10)))
        assertTrue("Passpoint and DPP still are", listOf(11, 12, 13).all { PairingNetworkTrust.hashIfTrustable(Facts(evil, it)) != null })
    }

    // ---- LOW L1: the alarm meets adbd down, and a port setting that outlives adbd ----

    @Test
    fun theAlarmSwitchesWirelessDebuggingOnBeforeLookingAtAnExistingListener() {
        val clock = MemClock().apply { last = 1_000_000L + 0; src = ClockSource.READ }
        val steps = ScriptSteps(clock).apply { foreign = true; truth = ArrayDeque(listOf(PairingRead.Found(100L))) }
        runBlocking { PairingHop.run(PairingHop.Via.ALARM, PairingRead.Unreadable(PairingRead.Why.NO_CONNECTION), steps, clock) }
        val wd = steps.calls.indexOf("wd")
        val connect = steps.calls.indexOf("connect")
        assertTrue("wd first (adbd is down at the alarm): ${steps.calls}", wd >= 0 && connect > wd)
    }
}
