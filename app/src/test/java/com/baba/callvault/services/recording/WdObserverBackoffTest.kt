/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.AdbSettingsFault
import com.baba.callvault.integrations.adb.ConnectServiceBackoff
import com.baba.callvault.server.RecorderConnection
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Merge of BabApps #143 (relaunch back-off) and #407 (Android 17 QPR3 redacts the app's own read of Wireless debugging):
 * the observer's early return for a change nothing could read must still end the back-off, because a real change of the
 * switch can make a service appear. Runs the real observer handler of the real service.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WdObserverBackoffTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R) // no recorder: the shell read can say nothing
        AdbSettingsFault.set(app, true) // the app's own read is redacted as on QPR3
        ConnectServiceBackoff.shared.reset()
    }

    @After
    fun tearDown() {
        AdbSettingsFault.set(app, false)
        ConnectServiceBackoff.shared.reset()
    }

    private fun runObserverHandler() {
        val service = Robolectric.buildService(DaemonKeepAliveService::class.java).get()
        DaemonKeepAliveService::class.java.getDeclaredMethod("handleWirelessDebuggingChange")
            .apply { isAccessible = true }.invoke(service)
    }

    @Test
    fun `a Wireless debugging change nobody could read ends the relaunch back-off`() {
        repeat(6) { ConnectServiceBackoff.shared.recordNoService(1_000L) }
        assertFalse("precondition: backing off", ConnectServiceBackoff.shared.check(1_001L).allowed)

        runObserverHandler()

        assertTrue("the back-off must be over", ConnectServiceBackoff.shared.check(1_001L).allowed)
    }

    /** The shell read, the commits (releaseHold) and the waits of the observer must not run on the main looper (BabApps #407). */
    @Test
    fun `the content observer only posts to the watch thread and the handler is reached from nowhere else`() {
        val src = listOf("src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt",
            "app/src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt")
            .map { java.io.File(it) }.first { it.exists() }.readText()
        val observer = src.substring(src.indexOf("private val wirelessDebuggingObserver"), src.indexOf("private val wdChangeWork"))
        assertTrue(observer.contains("wdWatch.post(wdChangeWork)"))
        assertFalse(observer.contains("handleWirelessDebuggingChange()"))
        assertTrue(src.contains("private val wdChangeWork = Runnable { handleWirelessDebuggingChange() }"))
        assertTrue("only the watch thread's runnable calls it", Regex("handleWirelessDebuggingChange\\(\\)").findAll(src).count() == 2)
    }
}
