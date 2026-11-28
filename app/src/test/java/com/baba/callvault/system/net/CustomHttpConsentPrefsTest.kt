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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** W3-G13 §2.5/§17.6: the stored http OK is void when the URL's host changes, bounded, and never exported. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CustomHttpConsentPrefsTest {

    private val prefs = AppPreferences(ApplicationProvider.getApplicationContext())

    @Test
    fun `the OK survives a change of path or port on the same host, and is void for another host`() {
        prefs.setTranscriptionCustomBaseUrl("http://192.168.1.5:8000/v1")
        prefs.grantCustomHttpConsent("192.168.1.5", "wifi:home")

        prefs.setTranscriptionCustomBaseUrl("http://192.168.1.5:9000/v2")
        assertEquals(setOf("wifi:home"), prefs.getCustomHttpConsentNetworks())

        prefs.setTranscriptionCustomBaseUrl("http://192.168.1.6:9000/v2")
        assertNull(prefs.getCustomHttpConsentHost())
        assertEquals(emptySet<String>(), prefs.getCustomHttpConsentNetworks())
    }

    @Test
    fun `an OK for another host replaces the earlier ones, and the set stays bounded`() {
        prefs.grantCustomHttpConsent("192.168.1.5", "wifi:home")
        prefs.grantCustomHttpConsent("10.0.0.2", "cell")
        assertEquals(setOf("cell"), prefs.getCustomHttpConsentNetworks())

        repeat(40) { prefs.grantCustomHttpConsent("10.0.0.2", "wifi-h:$it") }
        assertTrue(prefs.getCustomHttpConsentNetworks().size <= 32)
    }

    @Test
    fun `the OK is never exported`() {
        prefs.grantCustomHttpConsent("192.168.1.5", "wifi:home")

        val exported = prefs.exportToJson()
        assertFalse(exported.contains("transcription_custom_http_consent"))
    }
}
