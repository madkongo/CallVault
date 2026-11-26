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
import org.junit.Assert.assertFalse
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

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (condition()) return true
            Thread.sleep(25)
        }
        return condition()
    }

    @Test
    fun `off and on again in Shizuku mode, the same value at the end, is still not ours`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        ModeChangeWdRelease.onEnteredShizukuMode(app)
        val uri = Settings.Global.getUriFor("adb_wifi_enabled")
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0); cr.notifyChange(uri, null)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1); cr.notifyChange(uri, null)
        assertTrue("the away watch noted the change", waitFor(10_000) { WdAwayWatch.hasSeenChange })
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        baseline()
        assertEquals(WdActor.UNKNOWN, WdLedger.of(app).onOwner)
    }

    @Test
    fun `a process that started while another mode held the switch counts the unwatched time as a change`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        WdLedger.of(app).markLeftBuiltIn()
        WdAwayWatch.onProcessStart(app)
        assertTrue(WdLedger.of(app).changeNotedWhileAway)
        WdAwayWatch.stop(app)
    }

    @Test
    fun `every baseline reconciles, a value that differs from the ledger's drops ownership without any stay in another mode`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0) // the ledger says on and ours
        baseline()
        assertEquals(WdActor.UNKNOWN, WdLedger.of(app).onOwner)
    }

    @Test
    fun `the keep-alive's own baseline ends the away watch`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        ModeChangeWdRelease.onEnteredShizukuMode(app)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        baseline()
        assertFalse(WdLedger.of(app).isAway)
    }

    @Test
    fun `creating the ledger and arming the away watch from two threads at once never deadlocks (lock order: the ledger first, then the watch)`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        repeat(20) {
            WdLedger.forgetForTest()
            val a = Thread { WdLedger.of(app) }
            val b = Thread { WdAwayWatch.ensure(app) }
            a.start(); b.start()
            a.join(5_000); b.join(5_000)
            assertFalse("a deadlock between the ledger's creation and the away watch", a.isAlive || b.isAlive)
        }
        WdAwayWatch.stop(app)
    }
}
