/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.net

import com.baba.callvault.system.net.CleartextConsent.Status
import com.baba.callvault.system.net.CleartextNetworkKey.Net
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL

/**
 * W3-G13 §17.6 and the carry line r4 LOW-4: the http OK is per (host, network); only loopback never asks; a VPN never shares
 * one key; an unreadable network asks and keeps nothing; the send policy refuses before connecting.
 */
class CleartextConsentTest {

    private class MemoryStore : CleartextConsent.Store {
        var host: String? = null
        val networks = mutableMapOf<String, Boolean>()
        override fun consentOrigin() = host
        override fun consentNetworks(): Map<String, Boolean> = networks
        override fun grant(origin: String, networkKey: String, wasPrivate: Boolean) {
            if (this.host != origin) networks.clear()
            this.host = origin
            networks[networkKey] = wasPrivate
        }
    }

    private val noDns = CleartextHost.Resolver { null }
    private val store = MemoryStore()

    private fun status(url: String, key: String? = "wifi:home") = CleartextConsent.status(url, store, noDns) { key }

    @Test
    fun `https and loopback never ask`() {
        assertEquals(Status.NoQuestion, status("https://anything.example/v1"))
        assertEquals(Status.NoQuestion, status("http://127.0.0.1:8080/v1"))
        assertEquals(Status.NoQuestion, status("http://[::1]:9000/v1"))
        assertEquals(Status.NoQuestion, CleartextConsent.status("http://localhost/v1", store, CleartextHost.Resolver { listOf(byteArrayOf(127, 0, 0, 1)) }) { "wifi:home" })
    }

    @Test
    fun `localhost that does not resolve to loopback is not loopback`() {
        assertEquals(Status.Unresolved, status("http://localhost/v1"))
        val lan = CleartextHost.Resolver { listOf(byteArrayOf(192.toByte(), 168.toByte(), 1, 5)) }
        assertTrue(CleartextConsent.status("http://localhost/v1", store, lan) { "wifi:home" } is Status.Ask)
    }

    @Test
    fun `a private host asks per network, and the OK holds only on that network`() {
        assertEquals(Status.Ask("192.168.1.5", isPrivate = true, networkKey = "wifi:home", origin = "192.168.1.5:8000"), status("http://192.168.1.5:8000/v1"))
        store.grant("192.168.1.5:8000", "wifi:home", wasPrivate = true)

        assertEquals(Status.Allowed, status("http://192.168.1.5:8000/v1"))
        assertEquals(Status.Ask("192.168.1.5", isPrivate = true, networkKey = "wifi:cafe", origin = "192.168.1.5:8000"), status("http://192.168.1.5:8000/v1", key = "wifi:cafe"))
    }

    @Test
    fun `the emulator host address is not loopback, so it asks`() {
        assertTrue(status("http://10.0.2.2:8000/v1") is Status.Ask)
    }

    @Test
    fun `an OK is for its host only`() {
        store.grant("192.168.1.5:80", "wifi:home", wasPrivate = true)

        assertEquals(Status.Ask("192.168.1.6", isPrivate = true, networkKey = "wifi:home", origin = "192.168.1.6:80"), status("http://192.168.1.6/v1"))
    }

    @Test
    fun `an OK is for its port only`() {
        store.grant("192.168.1.5:8000", "wifi:home", wasPrivate = true)

        assertEquals(Status.Allowed, status("http://192.168.1.5:8000/v2"))
        assertEquals(Status.Ask("192.168.1.5", isPrivate = true, networkKey = "wifi:home", origin = "192.168.1.5:9000"), status("http://192.168.1.5:9000/v1"))
        assertEquals(Status.Ask("192.168.1.5", isPrivate = true, networkKey = "wifi:home", origin = "192.168.1.5:80"), status("http://192.168.1.5/v1"))
    }

    @Test
    fun `an unreadable network asks and the OK cannot be kept`() {
        store.grant("192.168.1.5:80", "wifi:home", wasPrivate = true)

        assertEquals(Status.Ask("192.168.1.5", isPrivate = true, networkKey = null, origin = "192.168.1.5:80"), status("http://192.168.1.5/v1", key = null))
    }

    @Test
    fun `a public host asks, an unresolved name is a network error, garbage is refused`() {
        assertEquals(Status.Ask("8.8.8.8", isPrivate = false, networkKey = "wifi:home", origin = "8.8.8.8:80"), status("http://8.8.8.8/v1"))
        assertEquals(Status.Unresolved, status("http://nas.local/v1"))
        assertEquals(Status.Refused, status("http://167772161/v1"))
        assertEquals(Status.Refused, status("ftp://192.168.1.5/v1"))
    }

    @Test
    fun `the custom policy refuses before connecting, allows with the OK, and refuses other http hosts`() {
        val policy = CleartextConsent.CustomServerPolicy("http://192.168.1.5:8000/v1", store, noDns, { "wifi:home" })

        assertEquals(HttpsOnly.Check.Refused(HttpsOnly.RefusalCause.NEEDS_CONSENT), policy.check(URL("http://192.168.1.5:8000/v1/audio/transcriptions")))
        store.grant("192.168.1.5:8000", "wifi:home", wasPrivate = true)
        assertEquals(HttpsOnly.Check.Allowed, policy.check(URL("http://192.168.1.5:8000/v1/audio/transcriptions")))
        assertEquals(HttpsOnly.Check.Refused(HttpsOnly.RefusalCause.NOT_ALLOWED), policy.check(URL("http://192.168.1.9:8000/v1")))
        assertEquals(HttpsOnly.Check.Allowed, policy.check(URL("https://elsewhere.example/v1")))
    }

    @Test
    fun `an OK given while the name resolved private does not hold once it resolves public`() {
        var answer: List<ByteArray>? = listOf(byteArrayOf(192.toByte(), 168.toByte(), 1, 5))
        val dns = CleartextHost.Resolver { answer }
        fun now() = CleartextConsent.status("http://nas.example.org/v1", store, dns) { "wifi:home" }

        val asked = now() as Status.Ask
        assertTrue(asked.isPrivate)
        store.grant(asked.origin, "wifi:home", wasPrivate = asked.isPrivate)
        assertEquals(Status.Allowed, now())

        answer = listOf(byteArrayOf(8, 8, 8, 8))
        assertEquals(Status.Ask("nas.example.org", isPrivate = false, networkKey = "wifi:home", origin = "nas.example.org:80"), now())
    }

    @Test
    fun `an OK given for a public address still holds when the name resolves private`() {
        var answer: List<ByteArray>? = listOf(byteArrayOf(8, 8, 8, 8))
        val dns = CleartextHost.Resolver { answer }
        store.grant("nas.example.org:80", "wifi:home", wasPrivate = false)

        assertEquals(Status.Allowed, CleartextConsent.status("http://nas.example.org/v1", store, dns) { "wifi:home" })
        answer = listOf(byteArrayOf(10, 0, 0, 7))
        assertEquals(Status.Allowed, CleartextConsent.status("http://nas.example.org/v1", store, dns) { "wifi:home" })
    }

    @Test(expected = java.net.UnknownHostException::class)
    fun `a name that does not resolve fails the send as a network error`() {
        CleartextConsent.CustomServerPolicy("http://nas.local/v1", store, noDns, { "wifi:home" }).check(URL("http://nas.local/v1"))
    }

    @Test
    fun `a pinned one-off allows only the host and port it was asked for`() {
        val policy = CleartextConsent.CustomServerPolicy("http://192.168.1.5/v1", store, noDns, { null }, pinnedOrigin = "192.168.1.5:80")

        assertEquals(HttpsOnly.Check.Allowed, policy.check(URL("http://192.168.1.5/v1")))
        assertEquals(HttpsOnly.Check.Refused(HttpsOnly.RefusalCause.NEEDS_CONSENT), policy.check(URL("http://192.168.1.5:8080/v1")))
    }

    // ---- the network key ----

    private val salt = "0123456789abcdef"
    private fun wifi(bssid: String?, handle: Long = 7) = Net(isVpn = false, isWifi = true, isCellular = false, bssid = bssid, handle = handle)
    private val cell = Net(isVpn = false, isWifi = false, isCellular = true, bssid = null, handle = 9, carrier = "42501")
    private val cellKey get() = CleartextNetworkKey.keyOf(cell, emptyList(), salt)!!
    private val vpn = Net(isVpn = true, isWifi = false, isCellular = false, bssid = null, handle = 11)

    @Test
    fun `wifi is keyed by the salted BSSID, never the BSSID itself, else by its handle`() {
        val key = CleartextNetworkKey.keyOf(wifi("AA:BB:CC:DD:EE:FF"), emptyList(), salt)!!
        assertTrue(key.startsWith("wifi:"))
        assertTrue(!key.contains("aa:bb", ignoreCase = true))
        assertEquals(key, CleartextNetworkKey.keyOf(wifi("aa:bb:cc:dd:ee:ff", handle = 99), emptyList(), salt))
        assertEquals("wifi-h:7", CleartextNetworkKey.keyOf(wifi("02:00:00:00:00:00"), emptyList(), salt))
        assertEquals("wifi-h:7", CleartextNetworkKey.keyOf(wifi(null), emptyList(), salt))
        assertTrue(cellKey.startsWith("cell:"))
        assertNull(CleartextNetworkKey.keyOf(null, emptyList(), salt))
    }

    @Test
    fun `a VPN is keyed by the one network under it, never by one shared key`() {
        val home = CleartextNetworkKey.keyOf(vpn, listOf(vpn, wifi("aa:bb:cc:dd:ee:01")), salt)
        val cafe = CleartextNetworkKey.keyOf(vpn, listOf(vpn, wifi("aa:bb:cc:dd:ee:02")), salt)

        assertEquals("vpn/" + CleartextNetworkKey.keyOf(wifi("aa:bb:cc:dd:ee:01"), emptyList(), salt), home)
        assertNotEquals(home, cafe)
        assertEquals("vpn/$cellKey", CleartextNetworkKey.keyOf(vpn, listOf(vpn, cell), salt))
    }

    @Test
    fun `the same Wi-Fi with the VPN on and off are two networks`() {
        val home = wifi("aa:bb:cc:dd:ee:01")

        assertNotEquals(CleartextNetworkKey.keyOf(home, listOf(home), salt), CleartextNetworkKey.keyOf(vpn, listOf(vpn, home), salt))
    }

    @Test
    fun `Wi-Fi plus always-on mobile data under a VPN gives the Wi-Fi's key, the same every time`() {
        val home = wifi("aa:bb:cc:dd:ee:01")
        val background = cell.copy(isForeground = false)
        val expected = "vpn/" + CleartextNetworkKey.keyOf(home, emptyList(), salt)

        repeat(3) { assertEquals(expected, CleartextNetworkKey.keyOf(vpn, listOf(vpn, home, background), salt)) }
        assertEquals(expected, CleartextNetworkKey.keyOf(vpn, listOf(background, vpn, home), salt))
    }

    @Test
    fun `two foreground networks under a VPN give the validated one, else the Wi-Fi Android makes the default`() {
        val home = wifi("aa:bb:cc:dd:ee:01")
        val wifiKey = "vpn/" + CleartextNetworkKey.keyOf(home, emptyList(), salt)

        assertEquals("vpn/$cellKey", CleartextNetworkKey.keyOf(vpn, listOf(vpn, home.copy(isValidated = false), cell), salt))
        assertEquals(wifiKey, CleartextNetworkKey.keyOf(vpn, listOf(vpn, home, cell), salt))
    }

    @Test
    fun `cellular is keyed per carrier, never by the raw MCC and MNC, and an unread carrier asks`() {
        val other = cell.copy(carrier = "310260")

        assertNotEquals(cellKey, CleartextNetworkKey.keyOf(other, emptyList(), salt))
        assertEquals(cellKey, CleartextNetworkKey.keyOf(cell.copy(handle = 77), emptyList(), salt))
        assertTrue(!cellKey.contains("42501"))
        assertNull(CleartextNetworkKey.keyOf(cell.copy(carrier = null), emptyList(), salt))
        assertNull(CleartextNetworkKey.keyOf(cell.copy(carrier = ""), emptyList(), salt))
        assertNull(CleartextNetworkKey.keyOf(cell.copy(carrier = "4250x"), emptyList(), salt))
    }

    @Test
    fun `a VPN over no network, over two Wi-Fis, or over background networks only asks`() {
        assertNull(CleartextNetworkKey.keyOf(vpn, listOf(vpn), salt))
        assertNull(CleartextNetworkKey.keyOf(vpn, listOf(vpn, wifi("aa:bb:cc:dd:ee:01"), wifi("aa:bb:cc:dd:ee:02", handle = 8)), salt))
        // r3: with no foreground network at all, only a single VALIDATED one gives a key (OneRunSendTest has the positive rows).
        assertNull(CleartextNetworkKey.keyOf(vpn, listOf(vpn, cell.copy(isForeground = false, isValidated = false)), salt))
        assertNull(CleartextNetworkKey.keyOf(vpn, listOf(vpn, cell.copy(isForeground = false), wifi("aa:bb:cc:dd:ee:01").copy(isForeground = false)), salt))
    }
}
