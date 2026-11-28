/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #375 (G03 §3.4, brief correction B5): a rule-skipped call's standby has no heads-up, and never loses Record. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QuietStandbyNoticeTest {

    private val app: Context get() = ApplicationProvider.getApplicationContext()
    private val nm: NotificationManager get() = app.getSystemService(NotificationManager::class.java)

    @Before fun channels() = RecordingNotificationHelper(app).createNotificationChannels()

    private fun recordActionPresent(n: android.app.Notification) =
        n.actions.orEmpty().any { it.title == app.getString(R.string.general_record) }

    @Test fun `the quiet channel exists and gives no heads-up`() {
        val quiet = nm.getNotificationChannel(RecordingNotificationHelper.CHANNEL_ID_QUIET)
        assertEquals(NotificationManager.IMPORTANCE_LOW, quiet.importance)
    }

    @Test fun `a quiet standby posts on the quiet channel with its Record action`() {
        val n = RecordingNotificationHelper(app).getNotification(RecordingServiceState.Standby(null, quiet = true))
        assertEquals(RecordingNotificationHelper.CHANNEL_ID_QUIET, n.channelId)
        assertTrue(recordActionPresent(n))
    }

    @Test fun `an ordinary standby stays on the recording channel`() {
        val n = RecordingNotificationHelper(app).getNotification(RecordingServiceState.Standby(null))
        assertEquals(RecordingNotificationHelper.CHANNEL_ID_SERVICE, n.channelId)
    }

    @Test fun `a quiet channel the user blocked falls back to the recording channel, keeping Record`() {
        val blocked = nm.getNotificationChannel(RecordingNotificationHelper.CHANNEL_ID_QUIET).apply {
            importance = NotificationManager.IMPORTANCE_NONE
        }
        nm.createNotificationChannel(blocked)
        assertEquals(NotificationManager.IMPORTANCE_NONE, nm.getNotificationChannel(RecordingNotificationHelper.CHANNEL_ID_QUIET).importance)
        val n = RecordingNotificationHelper(app).getNotification(RecordingServiceState.Standby(null, quiet = true))
        assertEquals(RecordingNotificationHelper.CHANNEL_ID_SERVICE, n.channelId)
        assertTrue(recordActionPresent(n))
    }

    @Test fun `the choice itself, row by row`() {
        assertEquals(RecordingNotificationHelper.CHANNEL_ID_QUIET, QuietStandbyChannel.choose(NotificationManager.IMPORTANCE_LOW).channelId)
        assertEquals(null, QuietStandbyChannel.choose(NotificationManager.IMPORTANCE_LOW).line?.render())
        val blocked = QuietStandbyChannel.choose(NotificationManager.IMPORTANCE_NONE)
        assertEquals(RecordingNotificationHelper.CHANNEL_ID_SERVICE, blocked.channelId)
        assertEquals("quiet standby: channel blocked by the user; posted on the recording channel", blocked.line?.render())
        val missing = QuietStandbyChannel.choose(null)
        assertEquals(RecordingNotificationHelper.CHANNEL_ID_SERVICE, missing.channelId)
        assertEquals("quiet standby: channel missing; posted on the recording channel", missing.line?.render())
    }

    @Test fun `the fallback line is written once per standby, not on every rebuild (r2 LOW)`() {
        val once = QuietStandbyChannel.LineOnce()
        val call1 = Any()
        assertTrue(once.shouldLog(call1))
        assertEquals(false, once.shouldLog(call1))
        assertEquals(false, once.shouldLog(call1))
        assertTrue("a new call's standby logs again", once.shouldLog(Any()))
    }

    @Test fun `a missing quiet channel falls back to the recording channel`() {
        nm.deleteNotificationChannel(RecordingNotificationHelper.CHANNEL_ID_QUIET)
        val n = RecordingNotificationHelper(app).getNotification(RecordingServiceState.Standby(null, quiet = true))
        assertEquals(RecordingNotificationHelper.CHANNEL_ID_SERVICE, n.channelId)
    }
}
