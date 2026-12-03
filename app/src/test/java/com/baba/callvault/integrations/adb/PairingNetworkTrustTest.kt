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
}
