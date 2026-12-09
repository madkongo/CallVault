/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BabApps #554 §7: `cmd wifi list-scan-results` and `list-networks` (format of WifiShellCommand), refused output and upper case. */
class ScanResultsParseTest {

    private val scan = """
            BSSID              Frequency      RSSI           Age(sec)     SSID                                 Flags
          02:15:B2:00:01:00       2447        -50          0.418     AndroidWifi                          [WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS][WPS]
          02:15:b2:00:01:01       5180        -61          1.003     AndroidWifi                          [WPA2-PSK-CCMP][ESS]
          02:15:b2:00:01:00       2447        -50          0.418     AndroidWifi                          [WPA2-PSK-CCMP][ESS]
          aa:bb:cc:00:00:09       2412        -70       >1000.0     Cafe Free WiFi                       [ESS]
          aa:bb:cc:00:00:0a       2412        -70          3.000                                          [ESS]
    """.trimIndent()

    @Test
    fun `rows become lower-case addresses with plain names, de-duplicated, hidden networks skipped`() {
        assertEquals(
            listOf("02:15:b2:00:01:00" to "AndroidWifi", "02:15:b2:00:01:01" to "AndroidWifi", "aa:bb:cc:00:00:09" to "Cafe Free WiFi"),
            WifiTrustParse.scanResults(scan),
        )
    }

    @Test
    fun `a refused or empty answer is unknown, not an empty list`() {
        assertNull(WifiTrustParse.scanResults(null))
        assertNull(WifiTrustParse.scanResults("Unknown command: list-scan-results"))
        assertNull(WifiTrustParse.scanResults(""))
    }

    @Test
    fun `siblings and saved networks nearby - current and already-trusted removed, names quoted as Android stores them`() {
        val current = WifiIdentity(ssid = "\"AndroidWifi\"", bssid = "02:15:b2:00:01:00")
        val (siblings, saved) = WifiTrustParse.candidates(
            WifiTrustParse.scanResults(scan),
            setOf("Cafe Free WiFi", "AndroidWifi"),
            current,
            trusted = emptySet(),
        )
        assertEquals(listOf(TrustEntry("02:15:b2:00:01:01", "\"AndroidWifi\"")), siblings)
        assertEquals(listOf(TrustEntry("aa:bb:cc:00:00:09", "\"Cafe Free WiFi\"")), saved)
        val (s2, _) = WifiTrustParse.candidates(WifiTrustParse.scanResults(scan), null, current, trusted = setOf("02:15:b2:00:01:01"))
        assertEquals(emptyList<TrustEntry>(), s2)
    }
}

/** BabApps #554 §7: the saved list. */
class SavedNetworksParseTest {

    @Test
    fun `saved names are read plain, a name with spaces survives`() {
        val out = """
            Network Id      SSID                         Security type
            0            AndroidWifi                      wpa2-psk
            3            Cafe Free WiFi                   open
        """.trimIndent()
        assertEquals(setOf("AndroidWifi", "Cafe Free WiFi"), WifiTrustParse.savedNetworks(out))
    }

    @Test
    fun `no networks is empty, an error is unknown`() {
        assertEquals(emptySet<String>(), WifiTrustParse.savedNetworks("No networks\n"))
        assertNull(WifiTrustParse.savedNetworks("Exception occurred while executing 'list-networks'"))
        assertNull(WifiTrustParse.savedNetworks(null))
    }
}
