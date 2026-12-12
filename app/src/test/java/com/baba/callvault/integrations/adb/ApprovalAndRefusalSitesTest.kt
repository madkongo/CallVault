/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G04-C r2: the decisions at two connect-time call sites, run through the extracted functions the sites now call.
 * N2-114: the release after a network approval. #399/N2-102: the refusal count at a Wireless-debugging connect.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ApprovalAndRefusalSitesTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Test
    fun `an approved network records our write, then releases, then reports true`() {
        val steps = mutableListOf<String>()
        val ok = AdbShell.settleNetworkApproval(approved = true, recordOurs = { steps += "record" }, release = { steps += "release" }, onFailed = { steps += "failed" })
        assertTrue(ok)
        assertEquals(listOf("record", "release"), steps)
    }

    @Test
    fun `a failed approval releases nothing and records nothing`() {
        val steps = mutableListOf<String>()
        val ok = AdbShell.settleNetworkApproval(approved = false, recordOurs = { steps += "record" }, release = { steps += "release" }, onFailed = { steps += "failed" })
        assertFalse(ok)
        assertEquals(listOf("failed"), steps)
    }

    @Test
    fun `a refusal with a recorder connected is not counted, through the real write`() {
        val prefs = AppPreferences(context)
        prefs.setAdbPaired(true)
        prefs.setPairingRefusals(0)
        repeat(4) { assertEquals(AdbShell.BaseConnect.PAIRING_REQUIRED, AdbShell.settleConnectRefusal(context, pairingRequired = true, recorderConnected = true)) }
        assertEquals(0, prefs.getPairingRefusals())
    }

    @Test
    fun `a refusal with no recorder up counts against a proven pairing`() {
        val prefs = AppPreferences(context)
        prefs.setAdbPaired(true)
        prefs.setPairingRefusals(0)
        AdbShell.settleConnectRefusal(context, pairingRequired = true, recorderConnected = false)
        assertEquals(1, prefs.getPairingRefusals())
    }

    @Test
    fun `a refusal that is not a pairing refusal is never counted`() {
        val prefs = AppPreferences(context)
        prefs.setAdbPaired(true)
        prefs.setPairingRefusals(0)
        assertEquals(AdbShell.BaseConnect.CONNECT_REFUSED, AdbShell.settleConnectRefusal(context, pairingRequired = false, recorderConnected = false))
        assertEquals(0, prefs.getPairingRefusals())
    }
}
