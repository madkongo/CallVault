/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.WifiTrustWire
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** BabApps #554 review round 2: the setting row (H-4), the recorder's route (M-1) and the client's unusable answers (sf M7). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Trust554Round2Test {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        Settings.Global.putInt(context.contentResolver, "boot_count", 3)
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        BoundedCall.forgetForTest()
        ShadowLog.clear()
        TrustRecorderClient.forgetSaidForTest()
    }

    @After
    fun tearDown() = RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)

    @Test
    fun `H-4 - an explicit choice is never greyed, the default with offline off is`() {
        assertTrue(TrustSettingRow.greyed(shizukuMode = false, offlineOn = false, explicit = null))
        assertFalse("explicit on, offline off: the user can turn it off", TrustSettingRow.greyed(false, false, explicit = true))
        assertFalse(TrustSettingRow.greyed(false, false, explicit = false))
        assertFalse(TrustSettingRow.greyed(false, offlineOn = true, explicit = null))
        assertFalse(TrustSettingRow.greyed(shizukuMode = true, offlineOn = false, explicit = null))
    }

    @Test
    fun `M-1 - the recorder's route counts only for the boot it was noted in, and unknown is no`() {
        assertFalse("nothing noted", TrustRoute.recorderOnLoopback(context))
        context.getSharedPreferences("cv_trust_route", Context.MODE_PRIVATE).edit().putInt("boot", 3).putBoolean("loopback", true).commit()
        assertTrue(TrustRoute.recorderOnLoopback(context))
        Settings.Global.putInt(context.contentResolver, "boot_count", 4)
        assertFalse("a launch of another boot proves nothing now", TrustRoute.recorderOnLoopback(context))
    }

    @Test
    fun `M-1 - no live connection is not on loopback (a listener that exists proves nothing)`() {
        assertFalse(TrustRoute.appOnLoopback(context))
    }

    @Test
    fun `sf M7 - an answer the client cannot use is said always-on, once, with the recorder's reason`() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.wifiTrust(any(), any()) } returns "v1;why=busy"
        RecorderConnection.onBinderReceived(recorder)
        assertEquals(null to "busy", TrustRecorderClient.guard())
        assertEquals(null to "busy", TrustRecorderClient.guard())
        val said = ShadowLog.getLogs().filter { it.msg.contains("TW_RECORDER op=guard busy") }
        assertTrue(ShadowLog.getLogs().map { it.msg }.toString(), said.size == 1)
    }

    @Test
    fun `R2-M3 - the recovery's allow at WD 0 marks Android's own 1 as ours before the allow`() {
        val steps = mutableListOf<String>()
        val entry = com.baba.callvault.server.TrustEntry("aa:bb:cc:dd:ee:ff", "net")
        val verified = JoinTrustRecovery.allowAsOurs(
            entry,
            mark = { steps += "mark$it" },
            allow = { steps += "allow${it.size}"; com.baba.callvault.server.TrustAllowReply(listOf(true), null) },
        )
        assertEquals(listOf("mark1", "allow1"), steps)
        assertEquals(true, verified)
    }
}
