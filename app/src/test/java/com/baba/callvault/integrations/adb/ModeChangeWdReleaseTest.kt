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
    private fun switchToShizuku() = RecorderBackend.switchTo(context, PrivilegedMode.SHIZUKU)

    @Test
    fun `our own switch is released when the mode changes to Shizuku and nothing needs it`() {
        switchToShizuku()
        assertEquals(0, wd())
        assertFalse(prefs.wasWirelessDebuggingEnabledByUs())
        assertTrue(timeline(), timeline().contains("mode change to Shizuku") && timeline().contains("release"))
    }

    @Test
    fun `the user's switch is never touched`() {
        prefs.setWirelessDebuggingEnabledByUs(false)
        switchToShizuku()
        assertEquals(1, wd())
        assertTrue(timeline(), timeline().contains("the user's, not ours"))
    }

    @Test
    fun `never turn it off is respected`() {
        prefs.setWirelessDebuggingNeverTurnOff(true)
        switchToShizuku()
        assertEquals(1, wd())
        assertTrue(timeline(), timeline().contains("Never turn it off"))
    }

    @Test
    fun `a Shizuku server started over Wireless debugging keeps it on and says why`() {
        ModeChangeWdRelease.shizukuProbe = { ShizukuProbe(true, "uid=2000 version=13") }
        switchToShizuku()
        assertEquals(1, wd())
        assertTrue(prefs.wasWirelessDebuggingEnabledByUs())
        assertTrue(timeline(), timeline().contains("Shizuku") && timeline().contains("uid=2000") && timeline().contains("kept"))
    }

    @Test
    fun `a root Shizuku does not need it`() {
        ModeChangeWdRelease.shizukuProbe = { ShizukuProbe(true, "uid=0 version=13") }
        switchToShizuku()
        assertEquals(0, wd())
    }

    @Test
    fun `a Shizuku whose adbd is held by USB debugging does not need it`() {
        ModeChangeWdRelease.shizukuProbe = { ShizukuProbe(true, "uid=2000 version=13") }
        ModeChangeWdRelease.usbHoldsAdbd = { true }
        switchToShizuku()
        assertEquals(0, wd())
    }

    @Test
    fun `an answering Shizuku whose identity cannot be read is kept, never guessed`() {
        ModeChangeWdRelease.shizukuProbe = { ShizukuProbe(true, "timed out") }
        switchToShizuku()
        assertEquals(1, wd())
    }

    @Test
    fun `during a call the release waits and runs after it`() {
        ModeChangeWdRelease.callUp = { true }
        switchToShizuku()
        assertEquals(1, wd())
        assertTrue(ModeChangeWdRelease.isPending(context))
        assertTrue(timeline(), timeline().contains("call"))
        ModeChangeWdRelease.retryIfPending(context) // still in the call
        assertEquals(1, wd())
        ModeChangeWdRelease.callUp = { false }
        ModeChangeWdRelease.retryIfPending(context)
        assertEquals(0, wd())
        assertFalse(ModeChangeWdRelease.isPending(context))
    }

    @Test
    fun `a pending release is dropped when the user has gone back to built-in mode`() {
        ModeChangeWdRelease.callUp = { true }
        switchToShizuku()
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)
        ModeChangeWdRelease.callUp = { false }
        ModeChangeWdRelease.retryIfPending(context)
        assertEquals(1, wd())
        assertFalse(ModeChangeWdRelease.isPending(context))
    }

    @Test
    fun `a pending release leaves the switch alone when the user took it over meanwhile`() {
        ModeChangeWdRelease.callUp = { true }
        switchToShizuku()
        prefs.setWirelessDebuggingEnabledByUs(false) // the user switched it themselves
        ModeChangeWdRelease.callUp = { false }
        ModeChangeWdRelease.retryIfPending(context)
        assertEquals(1, wd())
    }
}
