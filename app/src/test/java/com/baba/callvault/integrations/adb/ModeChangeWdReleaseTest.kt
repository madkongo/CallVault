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
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.RecorderBackend
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * BabApps #424: switching from built-in mode to Shizuku mode releases a Wireless debugging switch CallVault itself turned on, through
 * the normal release path and its rules; a switch that is the user's is never touched. Driven through the real [RecorderBackend.switchTo].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModeChangeWdReleaseTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cr get() = context.contentResolver
    private val prefs get() = AppPreferences(context)

    @Before
    fun setUp() {
        AdbSettingsFault.set(context, false)
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)
        prefs.setWirelessDebuggingEnabledByUs(true)
        prefs.setWirelessDebuggingNeverTurnOff(false)
        ModeChangeWdRelease.shizukuProbe = { ShizukuProbe(false, "no server") }
        ModeChangeWdRelease.usbHoldsAdbd = { false }
        ModeChangeWdRelease.callUp = { false }
    }

    @After
    fun tearDown() {
        ModeChangeWdRelease.shizukuProbe = { ShizukuProbe(false, "no server") }
        ModeChangeWdRelease.usbHoldsAdbd = { false }
        ModeChangeWdRelease.callUp = { false }
    }

    private fun wd() = Settings.Global.getInt(cr, "adb_wifi_enabled", -1)
    private fun timeline() = UsbDebuggingEvents.readForReport(context).orEmpty()
    // switchTo runs only inside the switch transaction's lock (W3-G05 §2.1); taken here as the runner does.
    private fun switchToShizuku() = com.baba.callvault.server.ModeSwitchRunner.underSwitchLock {
        RecorderBackend.switchTo(context, PrivilegedMode.SHIZUKU)
    }

    private fun root() { ModeChangeWdRelease.shizukuProbe = { ShizukuProbe(true, "uid=0 version=13") } }

    @Test
    fun `root Shizuku proven, ours, no call - released`() {
        root()
        switchToShizuku()
        assertEquals(0, wd())
        assertFalse(prefs.wasWirelessDebuggingEnabledByUs())
        assertTrue(timeline(), timeline().contains("mode change to Shizuku") && timeline().contains("release"))
    }

    @Test
    fun `USB debugging proven on - released`() {
        ModeChangeWdRelease.usbHoldsAdbd = { true }
        switchToShizuku()
        assertEquals(0, wd())
    }

    @Test
    fun `no Shizuku server and no USB proof - kept on with the reason`() {
        switchToShizuku()
        assertEquals(1, wd())
        assertTrue(timeline(), timeline().contains("kept on") && timeline().contains("no server"))
    }

    @Test
    fun `non-root Shizuku without USB proof - kept`() {
        ModeChangeWdRelease.shizukuProbe = { ShizukuProbe(true, "uid=2000 version=13") }
        switchToShizuku()
        assertEquals(1, wd())
        assertTrue(prefs.wasWirelessDebuggingEnabledByUs())
    }

    @Test
    fun `unreadable identity - kept`() {
        ModeChangeWdRelease.shizukuProbe = { ShizukuProbe(true, "timed out") }
        switchToShizuku()
        assertEquals(1, wd())
    }

    @Test
    fun `call up - kept, and nothing releases it later`() {
        root()
        ModeChangeWdRelease.callUp = { true }
        switchToShizuku()
        assertEquals(1, wd())
        assertTrue(timeline(), timeline().contains("a call is in progress"))
        ModeChangeWdRelease.callUp = { false }
        assertEquals(1, wd()) // no retry path exists
    }

    @Test
    fun `mode changed back before the write - kept`() {
        root()
        ModeChangeWdRelease.callUp = { prefs.setPrivilegedMode(PrivilegedMode.STANDALONE); false }
        switchToShizuku()
        assertEquals(1, wd())
        assertTrue(timeline(), timeline().contains("no longer Shizuku"))
    }

    @Test
    fun `the user's switch is never touched`() {
        root()
        prefs.setWirelessDebuggingEnabledByUs(false)
        switchToShizuku()
        assertEquals(1, wd())
        assertTrue(timeline(), timeline().contains("the user's, not ours"))
    }

    @Test
    fun `never turn it off is respected`() {
        root()
        prefs.setWirelessDebuggingNeverTurnOff(true)
        switchToShizuku()
        assertEquals(1, wd())
        assertTrue(timeline(), timeline().contains("Never turn it off"))
    }

    @Test
    fun `a state that cannot be read is kept`() {
        root()
        AdbSettingsFault.set(context, true) // the app's read is redacted, no shell to ask
        switchToShizuku()
        assertEquals(1, wd())
    }
}
