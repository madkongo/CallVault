/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import io.mockk.every
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W3-G05 §6 (G05-B): the launcher's offline re-arm restarts adbd, which stops a non-root Shizuku. It re-reads the mode right before
 * arming; anything but a readable built-in mode → no arm and one always-on line; the attempt stays unconnected, as today.
 * Through the real `launchWithAttempts` loop; only AdbShell's edges are faked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LauncherReReadTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val noArm = "not re-arming the off-Wi-Fi listener: the mode is no longer built-in"

    @Before
    fun setUp() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        java.io.File(app.filesDir, "usb_debugging_events.txt").delete()
        AppPreferences(app).setOfflineRecordingEnabled(true)
        mockkObject(AdbShell)
        every { AdbShell.ensureConnected(any()) } returns false
        every { AdbShell.forceReconnect(any()) } returns false
        every { AdbShell.adbdPersistentlyStopped() } returns false
        every { AdbShell.armLoopbackIfNeeded(any()) } returns false
    }

    @After
    fun tearDown() {
        unmockkAll()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AppPreferences(app).setOfflineRecordingEnabled(false)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        java.io.File(app.filesDir, "usb_debugging_events.txt").delete()
    }

    private fun attempts(): Boolean {
        val m = RecorderServerLauncher::class.java.getDeclaredMethod(
            "launchWithAttempts", Context::class.java, LaunchContext::class.java, String::class.java, Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        return m.invoke(RecorderServerLauncher, app, LaunchContext(BringUpCaller.OTHER), "/nowhere.apk", 10L) as Boolean
    }

    private fun timeline() = UsbDebuggingEvents.readForReport(app).orEmpty()

    @Test
    fun `Shizuku mode never re-arms the listener and says so`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)

        assertFalse(attempts())

        verify(exactly = 0) { AdbShell.armLoopbackIfNeeded(any()) }
        assertTrue(timeline(), timeline().contains(noArm))
    }

    @Test
    fun `an unreadable mode counts as not built-in`() {
        mockkConstructor(AppPreferences::class)
        every { anyConstructed<AppPreferences>().getPrivilegedMode() } throws IllegalStateException("unreadable")

        assertFalse(attempts())

        verify(exactly = 0) { AdbShell.armLoopbackIfNeeded(any()) }
    }

    @Test
    fun `built-in mode re-arms as today`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)

        assertFalse(attempts())

        verify(atLeast = 1) { AdbShell.armLoopbackIfNeeded(any()) }
        assertFalse(timeline().contains(noArm))
    }

    // ---- round 2 (rv-g05b-r1 general L1): the arm itself checks the mode at the last moment ----

    private fun armLocked(): com.baba.callvault.integrations.adb.LoopbackArm {
        // G04-D added the in-lock call re-check (mayProceed); null = no call block, as before.
        val m = AdbShell::class.java.getDeclaredMethod("armLoopbackLocked", Context::class.java, Function0::class.java).apply { isAccessible = true }
        val noCallBlock: () -> Any? = { null }
        return m.invoke(AdbShell, app, noCallBlock) as com.baba.callvault.integrations.adb.LoopbackArm
    }

    private fun armReachesTheRestart(mode: PrivilegedMode) {
        AppPreferences(app).setPrivilegedMode(mode)
        every { AdbShell["connectLoopback"](any<Context>()) } returnsMany listOf(false, false, true)
        every { AdbShell.connectViaWirelessDebuggingWithReason(any()) } returns AdbShell.BaseConnect.CONNECTED
        every { AdbShell.isLoopbackArmed(any()) } returns true
        mockkObject(com.baba.callvault.integrations.adb.AdbConnectionManager.Companion)
        every { com.baba.callvault.integrations.adb.AdbConnectionManager.getInstance(any()) } returns io.mockk.mockk(relaxed = true)
        mockkObject(com.baba.callvault.integrations.adb.AdbdChurnNotice)
        every { com.baba.callvault.integrations.adb.AdbdChurnNotice.around<Any?>(any(), any(), any(), any(), any(), any()) } returns null
    }

    @Test
    fun `the arm refuses at the last moment when the mode is no longer built-in, and says so`() {
        armReachesTheRestart(PrivilegedMode.SHIZUKU)

        armLocked()

        verify(exactly = 0) { com.baba.callvault.integrations.adb.AdbdChurnNotice.around<Any?>(any(), any(), any(), any(), any(), any()) }
        assertTrue(timeline(), timeline().contains("off-Wi-Fi listener not armed: the mode is no longer built-in"))
    }

    @Test
    fun `the arm in built-in mode goes on to the restart as today`() {
        armReachesTheRestart(PrivilegedMode.STANDALONE)

        armLocked()

        verify(exactly = 1) { com.baba.callvault.integrations.adb.AdbdChurnNotice.around<Any?>(any(), any(), any(), any(), any(), any()) }
    }
}
