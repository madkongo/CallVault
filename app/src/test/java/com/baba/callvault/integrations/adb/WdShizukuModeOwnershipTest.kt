/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.services.recording.DaemonKeepAliveService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G04-A (BabApps #434, the #424 residual): after a stay in Shizuku mode, an on we owned is only ours while it still reads the same. Driven through
 * the real mode-change release and the real baseline of the keep-alive's watch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WdShizukuModeOwnershipTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val cr get() = app.contentResolver

    @Before
    fun setUp() {
        AdbSettingsFault.set(app, false)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        Settings.Global.putInt(cr, "boot_count", 5)
        ModeChangeWdRelease.shizukuProbe = { ShizukuProbe(false, "no server") }
        ModeChangeWdRelease.usbHoldsAdbd = { false }
        ModeChangeWdRelease.callUp = { false }
        WdLedger.of(app).recordChange(1, WdActor.OURS, "we switched it on")
    }

    private fun baseline() {
        val service = Robolectric.buildService(DaemonKeepAliveService::class.java).get()
        DaemonKeepAliveService::class.java.getDeclaredMethod("baselineWirelessDebugging").apply { isAccessible = true }.invoke(service)
    }

    @Test
    fun `entering Shizuku mode stamps the ledger, and a value that changed meanwhile is not ours when built-in mode returns`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        ModeChangeWdRelease.onEnteredShizukuMode(app) // kept on (Shizuku not proven independent): the switch stays, the stamp is set
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0) // Shizuku, or the user, switched it while another mode ran
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        baseline()
        assertEquals(WdActor.UNKNOWN, WdLedger.of(app).onOwner)
        assertTrue(UsbDebuggingEvents.readForReport(app).orEmpty().contains("no longer treated as ours"))
    }

    @Test
    fun `a value that reads the same after Shizuku mode is still ours`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        ModeChangeWdRelease.onEnteredShizukuMode(app)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        baseline()
        assertEquals(WdActor.OURS, WdLedger.of(app).onOwner)
    }
}
