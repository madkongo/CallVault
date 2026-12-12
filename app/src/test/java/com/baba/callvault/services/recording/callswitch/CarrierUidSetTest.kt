/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import com.baba.callvault.services.recording.callswitch.CarrierUidSet.PlayerVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D3 (BabApps #393, R1-M4): the carrier far player by evidence. */
class CarrierUidSetTest {

    @Test fun `the system uid, the phone uid and an ImsService package under an app uid are all in the set`() {
        val set = CarrierUidSet.build(1000, 1001, setOf(10234), emptySet())
        assertEquals(setOf(1000, 1001, 10234), set.uids); assertTrue(set.imsFound)
        assertEquals(PlayerVerdict.CARRIER_ONLY, set.classify(listOf(10234)))
    }

    @Test fun `a package in the app call candidate list is never in the set`() {
        val set = CarrierUidSet.build(1000, 1001, setOf(10234, 10500), setOf(10500))
        assertFalse(10500 in set.uids)
        assertEquals(PlayerVerdict.FOREIGN, set.classify(listOf(10500)))
    }

    @Test fun `a PackageManager failure gives the system and phone uids and no ims`() {
        val set = CarrierUidSet.build(1000, 1001, null, emptySet())
        assertEquals(setOf(1000, 1001), set.uids); assertFalse(set.imsFound)
        val empty = CarrierUidSet.build(1000, 1001, emptySet(), emptySet())
        assertFalse("no IMS package found is imsFound=false", empty.imsFound)
    }

    @Test fun `no live player at all counts as carrier only (the Fold2 unlisted system track)`() {
        assertEquals(PlayerVerdict.CARRIER_ONLY, CarrierUidSet.build(1000, 1001, null, emptySet()).classify(emptyList()))
    }

    @Test fun `any player outside the set is foreign and an unreadable list is never trusted`() {
        val set = CarrierUidSet.build(1000, 1001, null, emptySet())
        assertEquals(PlayerVerdict.FOREIGN, set.classify(listOf(1000, 10123)))
        assertEquals(PlayerVerdict.UNREADABLE, set.classify(null))
    }

    @Test fun `a phone uid that is unreadable is left out, not guessed`() {
        val set = CarrierUidSet.build(1000, null, setOf(10234), emptySet())
        assertEquals(setOf(1000, 10234), set.uids)
    }

    @Test fun `encode and decode round trip, and a malformed tail is null`() {
        val set = CarrierUidSet.build(1000, 1001, setOf(10234), emptySet())
        val back = CarrierUidSet.decode(set.encode())!!
        assertEquals(set.uids, back.uids); assertEquals(set.imsFound, back.imsFound)
        assertNull(CarrierUidSet.decode(null)); assertNull(CarrierUidSet.decode("")); assertNull(CarrierUidSet.decode("uids=abc;ims=1"))
        assertNull(CarrierUidSet.decode("ims=1")); assertNull(CarrierUidSet.decode("uids=1;ims=x")); assertNull(CarrierUidSet.decode("garbage"))
    }
}
