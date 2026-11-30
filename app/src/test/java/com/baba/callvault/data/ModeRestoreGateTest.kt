/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.ui.screens.WifiApproveMarkHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-077 (G09-C, design 5.1): the Wi-Fi auto-approve mark written by 2.5.1 on a move to Shizuku is restored only where its
 * 2.5.1 gate (Wireless debugging control) allows it. 2.5.2 made the switch available in every mode, so the generic restore
 * would have switched it ON silently at the first start in Shizuku mode.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModeRestoreGateTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val id = "wd_auto_approve_network"

    /** What 2.5.1 left behind: the switch off, and the mark. */
    private fun from251(vararg marks: String) {
        prefs.setWifiNetworkAutoApproveEnabled(false)
        context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)
            .edit(commit = true) { putStringSet("mode_auto_disabled", marks.toSet()) }
    }

    @Test
    fun `off with a 2_5_1 mark in Shizuku mode stays off and keeps the mark`() {
        from251(id)
        val restored = prefs.restoreWhatModeCanDoAgain(PrivilegedMode.SHIZUKU)
        assertFalse(prefs.isWifiNetworkAutoApproveEnabled())
        assertTrue(prefs.isModeMarked(id))
        assertFalse(ModeCapability.WIFI_NETWORK_APPROVAL in restored)
    }

    @Test
    fun `the same mark in standalone mode is restored on, as 2_5_1 did`() {
        from251(id)
        val restored = prefs.restoreWhatModeCanDoAgain(PrivilegedMode.STANDALONE)
        assertTrue(prefs.isWifiNetworkAutoApproveEnabled())
        assertFalse(prefs.isModeMarked(id))
        assertTrue(ModeCapability.WIFI_NETWORK_APPROVAL in restored)
    }

    @Test
    fun `a Shizuku start then a standalone return still restores it once`() {
        from251(id)
        prefs.restoreWhatModeCanDoAgain(PrivilegedMode.SHIZUKU)
        prefs.restoreWhatModeCanDoAgain(PrivilegedMode.STANDALONE)
        assertTrue(prefs.isWifiNetworkAutoApproveEnabled())
    }

    @Test
    fun `other marks are restored in Shizuku mode as before`() {
        from251(id, "voip_recording")
        prefs.setVoipRecordingEnabled(false)
        prefs.restoreWhatModeCanDoAgain(PrivilegedMode.SHIZUKU)
        assertTrue(prefs.isVoipRecordingEnabled())
        assertTrue("the Wi-Fi mark must remain", prefs.isModeMarked(id))
        assertFalse(prefs.isModeMarked("voip_recording"))
    }

    @Test
    fun `no mark means no hint and nothing restored`() {
        prefs.setWifiNetworkAutoApproveEnabled(false)
        assertFalse(prefs.isModeMarked(id))
        prefs.restoreWhatModeCanDoAgain(PrivilegedMode.STANDALONE)
        assertFalse(prefs.isWifiNetworkAutoApproveEnabled())
    }

    @Test
    fun `an unreadable mark set restores nothing and shows no hint`() {
        prefs.setWifiNetworkAutoApproveEnabled(false)
        context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)
            .edit(commit = true) { putInt("mode_auto_disabled", 7) }
        assertTrue(prefs.restoreWhatModeCanDoAgain(PrivilegedMode.STANDALONE).isEmpty())
        assertFalse(prefs.isWifiNetworkAutoApproveEnabled())
        assertFalse(prefs.isModeMarked(id))
    }

    @Test
    fun `forgetting the mark removes only that mark`() {
        from251(id, "voip_recording")
        prefs.forgetModeMark(id)
        assertFalse(prefs.isModeMarked(id))
        assertTrue(prefs.isModeMarked("voip_recording"))
    }

    @Test
    fun `the hint shows only when off, marked and in Shizuku mode`() {
        assertTrue(WifiApproveMarkHint.shows(switchOn = false, marked = true, shizukuMode = true))
        assertFalse("standalone restores it, no hint", WifiApproveMarkHint.shows(false, true, false))
        assertFalse("on, no hint", WifiApproveMarkHint.shows(true, true, true))
        assertFalse("no mark, no hint", WifiApproveMarkHint.shows(false, false, true))
    }

    @Test
    fun `the gate table lists this switch with the 2_5_1 gate and no other switch differs`() {
        assertEquals(ModeCapability.WIRELESS_DEBUGGING_CONTROL, prefs.restoreGateCapabilities()[id])
        prefs.restoreGateCapabilities().filterKeys { it != id }.forEach { (k, v) ->
            assertEquals("restore gate of $k equals its switch gate", prefs.gatedSwitchCapabilities()[k], v)
        }
    }
}
