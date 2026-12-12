/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G07-A (design §0, checklist 12): the always-on keep-alive start line carries the exception's class name only, never its
 * message. Android's refusal text can name a component, and the rule is no `e.message` on an always-on line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveStartLogClassOnlyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class Refusing(base: Context) : ContextWrapper(base) {
        override fun startForegroundService(service: Intent?): android.content.ComponentName? =
            throw IllegalStateException("Not allowed to start service Intent { cmp=com.example.secret/.Svc }: app is in background uid 10234")
    }

    @Before
    fun setUp() {
        KeepAliveStartLog.forgetForTest()
        java.io.File(context.filesDir, "usb_debugging_events.txt").delete()
    }

    @Test
    fun `the structured line names the class and drops the message`() {
        val line = KeepAliveStartLog.line(IllegalStateException("Not allowed to start service Intent { cmp=com.example.secret/.Svc }"), false).render()
        assertTrue(line, line.contains("IllegalStateException"))
        assertFalse(line, line.contains("com.example.secret"))
        assertFalse(line, line.contains("Not allowed"))
        assertTrue(line, line.contains("batteryExempt=false"))
    }

    @Test
    fun `a real refused start writes no exception message to the always-on timeline`() {
        DaemonKeepAliveService.startOnce(Refusing(context), retryAttempt = 0)
        KeepAliveStartLog.drainForTest()
        val events = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(events, events.contains("keep-alive start refused: IllegalStateException"))
        assertFalse(events, events.contains("com.example.secret"))
        assertFalse(events, events.contains("uid 10234"))
    }
}
