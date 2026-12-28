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
import com.baba.callvault.system.health.NotificationChannelsReport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #564: the "Saving…" notice after a call has its own channel, so a person can switch it off in Android's settings while
 * keeping "Recording service" on, and with it the buzz when a recording starts (the buzz obeys that channel only).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SavingNoticeChannelTest {

    private val app: Context get() = ApplicationProvider.getApplicationContext()
    private val nm: NotificationManager get() = app.getSystemService(NotificationManager::class.java)

    @Before fun channels() {
        RecordingNotificationHelper.resetEnsuredForTest()
        RecordingNotificationHelper(app).createNotificationChannels()
    }

    @After fun reset() = RecordingNotificationHelper.resetEnsuredForTest()

    @Test fun `the saving notice is posted on its own channel, not the recording service one`() {
        val n = RecordingNotificationHelper(app).getSavingNotification()

        assertEquals("recording_channel_saving", n.channelId)
        assertEquals(RecordingNotificationHelper.CHANNEL_ID_SAVING, n.channelId)
        assertFalse(n.channelId == RecordingNotificationHelper.CHANNEL_ID_SERVICE)
    }

    @Test fun `the saving channel exists, is quiet and sits with the other recording channels`() {
        val saving = nm.getNotificationChannel(RecordingNotificationHelper.CHANNEL_ID_SAVING)

        assertNotNull("the channel a foreground notice uses must exist, or startForeground crashes the app", saving)
        assertEquals(NotificationManager.IMPORTANCE_LOW, saving.importance)
        assertEquals("recording_channel_group", saving.group)
        assertEquals(app.getString(R.string.recording_channel_saving_name), saving.name.toString())
        assertNull(saving.sound)
        assertFalse(saving.shouldVibrate())
    }

    @Test fun `ensureChannels creates the saving channel for an install that never had it`() {
        nm.deleteNotificationChannel(RecordingNotificationHelper.CHANNEL_ID_SAVING)
        assertNull(nm.getNotificationChannel(RecordingNotificationHelper.CHANNEL_ID_SAVING))

        RecordingNotificationHelper.ensureChannels(app, force = true)

        assertNotNull(nm.getNotificationChannel(RecordingNotificationHelper.CHANNEL_ID_SAVING))
    }

    @Test fun `the debug report names a missing saving channel`() {
        nm.deleteNotificationChannel(RecordingNotificationHelper.CHANNEL_ID_SAVING)

        val lines = NotificationChannelsReport.reportLines(app)

        assertTrue(lines.toString(), lines.contains("recording_channel_saving: MISSING"))
    }

    /** Boundary: switching the saving channel off leaves the recording-start buzz alone. Passes on the old code by nature. */
    @Test fun `a blocked saving channel does not silence the recording-start buzz`() {
        nm.getNotificationChannel(RecordingNotificationHelper.CHANNEL_ID_SAVING)?.let { blocked ->
            blocked.importance = NotificationManager.IMPORTANCE_NONE
            nm.createNotificationChannel(blocked)
        }

        assertEquals(RecordingNotificationHelper.CHANNEL_ID_SERVICE, BuzzGate.channelOf(BuzzKind.STATE_CHANGE))
        assertEquals(BuzzGate.Verdict.Buzz, BuzzGate.read(app, BuzzKind.STATE_CHANGE, vibrationEnabled = true))
    }
}
