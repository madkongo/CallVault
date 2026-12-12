/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G04-C (Q10, N2-034): a service at this phone's own address with nothing on loopback is dialled at that address, and only that one. */
class PairingAddressOnlyTest {

    @Test
    fun `only the nothing-on-loopback drop may be used by address`() {
        assertTrue(MdnsServiceVerdict.usableByAddressOnly(MdnsServiceVerdict.NOTHING_LISTENING_ON_LOOPBACK))
        assertFalse(MdnsServiceVerdict.usableByAddressOnly(MdnsServiceVerdict.HOST_NOT_ON_THIS_DEVICE))
        assertFalse(MdnsServiceVerdict.usableByAddressOnly(MdnsServiceVerdict.HOST_UNRESOLVED))
        assertFalse(MdnsServiceVerdict.usableByAddressOnly(MdnsServiceVerdict.ACCEPTED))
    }

    @Test
    fun `the verdict order still drops a neighbour before the loopback probe runs`() {
        var probed = false
        val verdict = MdnsServiceVerdict.of("10.0.0.9", isOneOfOurAddresses = { false }, isLoopbackPortTaken = { probed = true; false })
        assertEquals(MdnsServiceVerdict.HOST_NOT_ON_THIS_DEVICE, verdict)
        assertFalse(probed)
    }

    @Test
    fun `with nothing on loopback only the resolved address is dialled`() {
        assertEquals(listOf("192.168.1.5"), ConnectBeforeEnable.hostsToTry("192.168.1.5", hostOnly = true))
        assertEquals(listOf("127.0.0.1", "192.168.1.5"), ConnectBeforeEnable.hostsToTry("192.168.1.5", hostOnly = false))
    }

    @Test
    fun `address-only with no resolved address falls back to loopback rather than dialling nothing`() {
        assertEquals(listOf("127.0.0.1"), ConnectBeforeEnable.hostsToTry(null, hostOnly = true))
        assertEquals(listOf("127.0.0.1"), ConnectBeforeEnable.hostsToTry("", hostOnly = true))
    }

    @Test
    fun `tryHosts with address-only dials the address once and never loopback`() {
        val dialled = mutableListOf<String>()
        val got = ConnectBeforeEnable.tryHosts("192.168.1.5", 40123, 8_000, { 0 }, { h, _ -> dialled += h; true }, hostOnly = true) {}
        assertEquals("192.168.1.5", got)
        assertEquals(listOf("192.168.1.5"), dialled)
    }
}
