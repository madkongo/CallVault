/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.net

import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.net.CleartextConsent.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.URL

/**
 * BabApps #640 (GitHub #99): "Always allow for this server" keeps the http OK for the origin on every network, so a Wi-Fi whose
 * BSSID is hidden (a new `wifi-h:` handle at each reconnect) or an unreadable network no longer asks each time. Through the app's
 * prefs store, as the send and the settings field read it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HttpConsentEveryNetworkTest {

    private val prefs = AppPreferences(ApplicationProvider.getApplicationContext())
    private val store = CustomServerNet.PrefsStore(prefs)
    private val noDns = CleartextHost.Resolver { null }
    private val url = "http://192.168.1.5:8000/v1"
    private val origin = "192.168.1.5:8000"
    private val refusingToken = OneRunToken { Long.MAX_VALUE }

    private fun status(u: String = url, key: String?, dns: CleartextHost.Resolver = noDns) = CleartextConsent.status(u, store, dns) { key }

    private fun always(wasPrivate: Boolean = true, at: String = origin) =
        prefs.grantCustomHttpConsent(at, CleartextConsent.EVERY_NETWORK, wasPrivate)

    @Test
    fun `an every-network OK holds after a reconnect gives a new wifi-h handle, and on an unreadable network`() {
        prefs.setTranscriptionCustomBaseUrl(url)
        always()

        assertEquals(Status.Allowed, status(key = "wifi-h:101"))
        assertEquals(Status.Allowed, status(key = "wifi-h:102"))
        assertEquals(Status.Allowed, status(key = null))
        assertTrue(prefs.hasCustomHttpConsentEveryNetwork(origin))
    }

    @Test
    fun `the send policy allows an every-network OK with no network key and no one-run token`() {
        always()
        val policy = CleartextConsent.CustomServerPolicy(url, store, noDns, { null }, oneRun = refusingToken)

        assertEquals(HttpsOnly.Check.Allowed, policy.check(URL("$url/audio/transcriptions")))
    }

    @Test
    fun `an every-network OK is for its host and port only`() {
        always()

        assertEquals(Status.Ask("192.168.1.5", isPrivate = true, networkKey = null, origin = "192.168.1.5:9000"), status("http://192.168.1.5:9000/v1", key = null))
        assertEquals(Status.Ask("192.168.1.6", isPrivate = true, networkKey = "wifi-h:3", origin = "192.168.1.6:8000"), status("http://192.168.1.6:8000/v1", key = "wifi-h:3"))
        assertFalse(prefs.hasCustomHttpConsentEveryNetwork("192.168.1.6:8000"))
    }

    @Test
    fun `forget brings the question back on every network`() {
        prefs.setTranscriptionCustomBaseUrl(url)
        always()
        prefs.grantCustomHttpConsent(origin, "wifi:home", wasPrivate = true)

        prefs.forgetCustomHttpConsent()

        assertEquals(Status.Ask("192.168.1.5", isPrivate = true, networkKey = null, origin = origin), status(key = null))
        assertEquals(Status.Ask("192.168.1.5", isPrivate = true, networkKey = "wifi:home", origin = origin), status(key = "wifi:home"))
        assertFalse(prefs.hasCustomHttpConsentEveryNetwork(origin))
    }

    @Test
    fun `the every-network OK survives the per-network cap`() {
        always()
        repeat(40) { prefs.grantCustomHttpConsent(origin, "wifi-h:$it", wasPrivate = true) }

        assertTrue(prefs.getCustomHttpConsentNetworks().size <= 32)
        assertEquals(Status.Allowed, status(key = "wifi-h:999"))
    }

    // ---- boundaries: pass on the old code by nature, named only in the mutations' kills ----

    @Test
    fun `an every-network OK given while the name resolved private does not hold once it resolves public`() {
        var answer: List<ByteArray>? = listOf(byteArrayOf(192.toByte(), 168.toByte(), 1, 5))
        val dns = CleartextHost.Resolver { answer }
        always(wasPrivate = true, at = "nas.example.org:80")
        answer = listOf(byteArrayOf(8, 8, 8, 8))

        assertEquals(Status.Ask("nas.example.org", isPrivate = false, networkKey = null, origin = "nas.example.org:80"), status("http://nas.example.org/v1", key = null, dns = dns))
    }

    @Test
    fun `a new address voids the every-network OK, a new path keeps it`() {
        prefs.setTranscriptionCustomBaseUrl(url)
        always()

        prefs.setTranscriptionCustomBaseUrl("http://192.168.1.5:8000/v2")
        assertEquals(Status.Allowed, CleartextConsent.status("http://192.168.1.5:8000/v2", store, noDns) { null })

        prefs.setTranscriptionCustomBaseUrl("http://192.168.1.5:9000/v1")
        prefs.setTranscriptionCustomBaseUrl(url)
        assertTrue(status(key = null) is Status.Ask)
    }

    @Test
    fun `the per-network OK is unchanged, it holds on its own network only and asks on an unreadable one`() {
        prefs.grantCustomHttpConsent(origin, "wifi:home", wasPrivate = true)

        assertEquals(Status.Allowed, status(key = "wifi:home"))
        assertEquals(Status.Ask("192.168.1.5", isPrivate = true, networkKey = "wifi-h:5", origin = origin), status(key = "wifi-h:5"))
        assertEquals(Status.Ask("192.168.1.5", isPrivate = true, networkKey = null, origin = origin), status(key = null))
    }
}
