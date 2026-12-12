/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #554 §7: the A17 `WifiNetwork(bssid, ssid)` keystore, the `adb_wifi` section, and no name in any line. */
class TrustedListParseTest {

    private val home = WifiIdentity(ssid = "\"Home Net\"", bssid = "aa:bb:cc:dd:ee:01")

    /** Binary XML as Android 17 writes `AdbAuthorizationStore`: the name sits next to the address, between type and length bytes. */
    private val a17Abx = "ABX\u0000\u0001/\u0010keyStore/\u0011wifiNetwork?\u0011bb:cc:dd:ee:ff:02 \u0004ssid\u0000\n\"Home Net\"3\u0001"

    private fun dump(keystore: String, adbWifi: String? = null) =
        "ADB MANAGER STATE (dumpsys adb):\n  debugging_manager={\n    keystore=$keystore\n  }\n" +
            (adbWifi?.let { "  adb_wifi={\n    enabled=$it\n  }\n" } ?: "")

    @Test
    fun `17 - a network trusted by name only is trusted when the name is matched (3-argument API)`() {
        assertEquals(true, WifiTrustParse.isTrusted(dump(a17Abx), home, byName = true))
    }

    @Test
    fun `11-16 - the name is never matched, only the address`() {
        assertEquals(false, WifiTrustParse.isTrusted(dump(a17Abx), home, byName = false))
    }

    @Test
    fun `the address alone is enough on every API`() {
        val other = WifiIdentity(ssid = "\"Other\"", bssid = "BB:CC:DD:EE:FF:02")
        assertEquals(true, WifiTrustParse.isTrusted(dump(a17Abx), other, byName = false))
    }

    @Test
    fun `a name outside the keystore field does not count`() {
        val d = "ADB MANAGER STATE (dumpsys adb):\n  debugging_manager={\n    keystore=<keyStore/>\n  }\n  note=\"Home Net\"\n"
        assertEquals(false, WifiTrustParse.isTrusted(d, home, byName = true))
    }

    @Test
    fun `an unreadable dump is unknown, not untrusted`() {
        assertNull(WifiTrustParse.isTrusted(null, home, byName = true))
        assertNull(WifiTrustParse.isTrusted("cmd: Permission denial", home, byName = true))
    }

    @Test
    fun `the empty name never matches`() {
        assertFalse(WifiTrustParse.keystoreHoldsName("\"\"abc", "\"\""))
    }

    @Test
    fun `the A17 adb_wifi section - present means reconnect behaviour, enabled is read`() {
        assertEquals(true, WifiTrustParse.hasAdbWifiSection(dump(a17Abx, adbWifi = "true")))
        assertEquals(true, WifiTrustParse.adbWifiEnabled(dump(a17Abx, adbWifi = "true")))
        assertEquals(false, WifiTrustParse.adbWifiEnabled(dump(a17Abx, adbWifi = "false")))
        assertEquals(false, WifiTrustParse.hasAdbWifiSection(dump("<keyStore/>")))
        assertNull(WifiTrustParse.adbWifiEnabled(dump("<keyStore/>")))
        assertNull(WifiTrustParse.hasAdbWifiSection("not a dump"))
    }

    @Test
    fun `the name never appears in a snapshot's, an entry's or a reply's text`() {
        val entry = TrustEntry(home.bssid, home.ssid)
        val snap = TrustSnapshot(entry, true, false, 0, false, 3, 4, listOf(entry), listOf(entry), true)
        for (text in listOf(entry.toString(), snap.toString(), TrustAllowReply(listOf(true), null).toString())) {
            assertFalse(text, text.contains("Home"))
            assertFalse(text, text.contains("aa:bb"))
        }
    }

    @Test
    fun `the wire round-trips every field and a name with any byte`() {
        val odd = TrustEntry("AA:BB:CC:DD:EE:03", "\"a;b=c,d/é\"")
        val snap = TrustSnapshot(odd, null, true, 1, null, 3, 250, listOf(odd), emptyList(), false)
        val back = WifiTrustWire.decodeSnapshot(WifiTrustWire.encode(snap))!!
        assertEquals(odd, back.current)
        assertEquals("aa:bb:cc:dd:ee:03", back.current!!.bssid)
        assertNull(back.trusted)
        assertEquals(true, back.served)
        assertEquals(1, back.wdSetting)
        assertNull(back.reconnectMode)
        assertEquals(3, back.apiShape)
        assertEquals(250, back.entries)
        assertEquals(listOf(odd), back.siblings)
        assertFalse(back.nearbyReadable)
        assertNull("not v1", WifiTrustWire.decodeSnapshot("v2;cur="))
        assertNull("an old recorder answers null", WifiTrustWire.decodeSnapshot(null))
        val reply = WifiTrustWire.decodeAllow(WifiTrustWire.encodeAllow(TrustAllowReply(listOf(true, false, null), null)))!!
        assertEquals(listOf(true, false, null), reply.verified)
        assertEquals("busy", WifiTrustWire.decodeAllow("v1;refused=busy")!!.refused)
        assertTrue(WifiTrustWire.decodeVerdict("v1;ok=0;why=NOT_USB_DEBUGGING") == (false to "NOT_USB_DEBUGGING"))
    }
}
