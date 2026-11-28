/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.system.net

import com.baba.callvault.testing.SourceBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL

/**
 * G13-A r3 (BabApps #443, general r2 M1): an OK on a network whose key cannot be read is a ONE-RUN token: in memory only, 60 s,
 * bound to the origin and to the private/public class the dialog showed, spent by exactly one send, never stored.
 */
class OneRunSendTest {

    private var now = 1_000_000L
    private val token = OneRunToken { now }
    private val store = object : CleartextConsent.Store {
        var wrote = 0
        override fun consentOrigin(): String? = null
        override fun consentNetworks(): Map<String, Boolean> = emptyMap()
        override fun grant(origin: String, networkKey: String, wasPrivate: Boolean) { wrote++ }
    }
    private val noDns = CleartextHost.Resolver { null }
    private val url = "http://192.168.1.5:8000/v1"
    private val origin = "192.168.1.5:8000"

    /** One send: a policy as the transcription worker builds it, with no readable network key. */
    private fun send(resolver: CleartextHost.Resolver = noDns, to: String = url) =
        CleartextConsent.CustomServerPolicy(url, store, resolver, { null }, oneRun = token, oneRunName = "a.m4a").check(URL(to))

    private val allowed = HttpsOnly.Check.Allowed
    private val refused = HttpsOnly.Check.Refused(HttpsOnly.RefusalCause.NEEDS_CONSENT)

    @Test
    fun `one send passes, all of its requests, and nothing is written`() {
        token.grant(origin, isPrivate = true, name = "a.m4a")
        val policy = CleartextConsent.CustomServerPolicy(url, store, noDns, { null }, oneRun = token, oneRunName = "a.m4a")

        assertEquals(allowed, policy.check(URL(url)))
        assertEquals(allowed, policy.check(URL("$url/audio")))
        assertEquals(0, store.wrote)
    }

    @Test
    fun `a second send is refused`() {
        token.grant(origin, isPrivate = true, name = "a.m4a")

        assertEquals(allowed, send())
        assertEquals(refused, send())
    }

    @Test
    fun `the token expires after 60 seconds`() {
        token.grant(origin, isPrivate = true, name = "a.m4a")
        now += 60_001

        assertEquals(refused, send())
    }

    @Test
    fun `a send just inside 60 seconds passes`() {
        token.grant(origin, isPrivate = true, name = "a.m4a")
        now += 59_999

        assertEquals(allowed, send())
    }

    @Test
    fun `another origin is refused and does not spend the token`() {
        token.grant("192.168.1.9:8000", isPrivate = true, name = "a.m4a")

        assertEquals(refused, send())
        assertTrue(token.claim("192.168.1.9:8000", isPrivate = true, "a.m4a"))
    }

    @Test
    fun `a changed address class is refused`() {
        // The name resolved private at the OK, and public now.
        token.grant("nas.local:80", isPrivate = true, name = "a.m4a")
        val publicNow = CleartextHost.Resolver { listOf(byteArrayOf(8, 8, 8, 8)) }
        val policy = CleartextConsent.CustomServerPolicy("http://nas.local/v1", store, publicNow, { null }, oneRun = token, oneRunName = "a.m4a")

        assertEquals(refused, policy.check(URL("http://nas.local/v1")))
        assertTrue(token.claim("nas.local:80", isPrivate = true, "a.m4a"))
    }

    @Test
    fun `a readable network key never touches the token`() {
        token.grant(origin, isPrivate = true, name = "a.m4a")
        val policy = CleartextConsent.CustomServerPolicy(url, store, noDns, { "wifi:home" }, oneRun = token, oneRunName = "a.m4a")

        assertEquals(refused, policy.check(URL(url)))
        assertTrue(token.claim(origin, isPrivate = true, "a.m4a"))
    }

    @Test
    fun `a retry holds no token, and the run's end clears it`() {
        token.grant(origin, isPrivate = true, name = "a.m4a")
        assertTrue(token.holds("a.m4a"))
        assertFalse(token.holds("b.m4a"))

        token.finish("a.m4a")

        assertFalse(token.holds("a.m4a"))
        assertFalse(token.claim(origin, isPrivate = true, "a.m4a"))
    }

    @Test
    fun `a new grant replaces the old one`() {
        token.grant(origin, isPrivate = true, name = "a.m4a")
        token.grant(origin, isPrivate = true, name = "b.m4a")

        assertFalse(token.holds("a.m4a"))
        assertTrue(token.holds("b.m4a"))
    }

    @Test
    fun `the token lives in memory only`() {
        val code = SourceBlock.file("system/net/OneRunToken.kt")

        for (word in listOf("Preferences", "WorkManager", "Data.Builder", "androidx.work", "Room", "java.io.File", "SharedPreferences")) {
            assertFalse("the token touches $word", code.contains(word))
        }
    }

    @Test
    fun `the dialog's OK on an unreadable key sends one waiting recording now, from the token, never a retry`() {
        val rows = SourceBlock.file("ui/screens/SettingsTranscriptionServiceRows.kt")
        val requeue = SourceBlock.file("transcription/HttpOkRequeue.kt")
        val worker = SourceBlock.file("transcription/TranscriptionWorker.kt")

        assertTrue(rows.contains("HttpOkRequeue.oneNow(context"))
        assertTrue(requeue.indexOf("HttpOneRun.token.grant") in 0 until requeue.indexOf("TranscriptionScheduler.requestNow", requeue.indexOf("fun oneNow")))
        assertTrue("the worker still retries the one-run send", worker.contains("HttpOneRun.token.holds"))
        assertTrue("the run's end does not clear the token", worker.contains("HttpOneRun.token.finish"))
    }

    @Test
    fun `under a VPN with no foreground network, the single validated one gives the key, several or none give null`() {
        val salt = "0123456789abcdef"
        val vpn = CleartextNetworkKey.Net(isVpn = true, isWifi = false, isCellular = false, bssid = null, handle = 11)
        val home = CleartextNetworkKey.Net(isVpn = false, isWifi = true, isCellular = false, bssid = "aa:bb:cc:dd:ee:01", handle = 7, isForeground = false)
        val cell = CleartextNetworkKey.Net(isVpn = false, isWifi = false, isCellular = true, bssid = null, handle = 9, isForeground = false, carrier = "42501")
        val homeKey = CleartextNetworkKey.keyOf(home.copy(isForeground = true), emptyList(), salt)

        assertEquals("vpn/$homeKey", CleartextNetworkKey.keyOf(vpn, listOf(vpn, home), salt))
        // r3 LOW-F: a non-validated network beside the validated one (a LAN-only Wi-Fi) means no key.
        assertNull(CleartextNetworkKey.keyOf(vpn, listOf(vpn, home, cell.copy(isValidated = false)), salt))
        assertNull(CleartextNetworkKey.keyOf(vpn, listOf(vpn, home, cell), salt))
        assertNull(CleartextNetworkKey.keyOf(vpn, listOf(vpn, home.copy(isValidated = false)), salt))
        assertNull(CleartextNetworkKey.keyOf(vpn, listOf(vpn), salt))
    }

    @Test
    fun `a notice tap on a refused or unresolved address shows its reason`() {
        val refusedReason = com.baba.callvault.ui.screens.HttpOkQuestion.reasonRes(CleartextConsent.Status.Refused)
        val unresolvedReason = com.baba.callvault.ui.screens.HttpOkQuestion.reasonRes(CleartextConsent.Status.Unresolved)

        assertEquals(com.baba.callvault.R.string.g13a_http_notice_refused, refusedReason)
        assertEquals(com.baba.callvault.R.string.g13a_http_notice_unresolved, unresolvedReason)
        assertNull(com.baba.callvault.ui.screens.HttpOkQuestion.reasonRes(CleartextConsent.Status.Allowed))
        assertTrue(SourceBlock.file("ui/screens/SettingsTranscriptionServiceRows.kt").contains("HttpOkQuestion.OnTap.NOTHING ->"))
        assertTrue(SourceBlock.file("ui/screens/SettingsTranscriptionServiceRows.kt").contains("HttpOkQuestion.reasonRes("))
    }

    @Test
    fun `the dialog says plainly that an unreadable network is a one-send OK`() {
        val dialog = SourceBlock.file("ui/screens/SettingsHttpConsent.kt")

        assertTrue(dialog.contains("R.string.g13a_http_consent_once"))
        assertTrue(dialog.contains("ask.networkKey == null"))
    }

    @Test
    fun `the token serves only the recording it was given for`() {
        token.grant(origin, isPrivate = true, name = "a.m4a")

        assertFalse(token.claim(origin, isPrivate = true, name = "b.m4a"))
        assertFalse(token.claim(origin, isPrivate = true, name = null))
        val other = CleartextConsent.CustomServerPolicy(url, store, noDns, { null }, oneRun = token, oneRunName = "b.m4a")
        assertEquals(refused, other.check(URL(url)))
        assertTrue(token.claim(origin, isPrivate = true, name = "a.m4a"))
    }

    @Test
    fun `the claiming send is checked again on every hop, by origin and by class`() {
        token.grant("nas.local:80", isPrivate = true, name = "a.m4a")
        var addr = byteArrayOf(192.toByte(), 168.toByte(), 1, 5)
        val resolver = CleartextHost.Resolver { listOf(addr) }
        val policy = CleartextConsent.CustomServerPolicy("http://nas.local/v1", store, resolver, { null }, oneRun = token, oneRunName = "a.m4a")

        assertEquals(allowed, policy.check(URL("http://nas.local/v1")))
        assertEquals("another port", refused, policy.check(URL("http://nas.local:8080/v1")))
        addr = byteArrayOf(8, 8, 8, 8)
        assertEquals("the name now resolves public", refused, policy.check(URL("http://nas.local/v1")))
        addr = byteArrayOf(192.toByte(), 168.toByte(), 1, 5)
        assertEquals(allowed, policy.check(URL("http://nas.local/v1")))
    }

    @Test
    fun `under a VPN a validated network next to a non-validated one gives no key`() {
        val salt = "0123456789abcdef"
        val vpn = CleartextNetworkKey.Net(isVpn = true, isWifi = false, isCellular = false, bssid = null, handle = 11)
        val cell = CleartextNetworkKey.Net(isVpn = false, isWifi = false, isCellular = true, bssid = null, handle = 9, isForeground = false, carrier = "42501")
        val lanWifi = CleartextNetworkKey.Net(isVpn = false, isWifi = true, isCellular = false, bssid = "aa:bb:cc:dd:ee:01", handle = 7, isForeground = false, isValidated = false)

        assertNull(CleartextNetworkKey.keyOf(vpn, listOf(vpn, cell, lanWifi), salt))
        assertEquals(true, CleartextNetworkKey.keyOf(vpn, listOf(vpn, cell), salt)?.startsWith("vpn/cell:"))
    }
}
