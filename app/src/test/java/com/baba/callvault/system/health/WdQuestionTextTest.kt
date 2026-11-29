/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Round 3 (L3): the "who switched it off?" question says what is true NOW. With the recorder down, calls are not being recorded. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WdQuestionTextTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val nm get() = context.getSystemService(NotificationManager::class.java)

    @Before fun setUp() {
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        context.getSharedPreferences("cv_health_alerts", Context.MODE_PRIVATE).edit().clear().commit()
        nm.cancelAll()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
    }

    @After fun tearDown() { RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R) }

    private fun text(): String {
        val n: Notification = shadowOf(nm).getNotification(4736)!!
        return n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
    }

    @Test fun `with the recorder down the question says calls are not being recorded now`() {
        SilentFailureNotifier.askWirelessDebuggingTurnedOff(context, nobodyKnows = true)
        val t = text()
        assertTrue(t, t.contains("Calls aren't being recorded until Wireless debugging is back on"))
        assertTrue(t, !t.contains("after the next restart"))
    }

    @Test fun `with a recorder up the question keeps the after-the-next-restart words`() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        RecorderConnection.onBinderReceived(recorder)
        SilentFailureNotifier.askWirelessDebuggingTurnedOff(context, nobodyKnows = true)
        assertTrue(text(), text().contains("after the next restart"))
    }
}
