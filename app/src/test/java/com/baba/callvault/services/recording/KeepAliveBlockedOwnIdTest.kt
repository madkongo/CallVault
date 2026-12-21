/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.RecorderBackend
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #692 (OPPO CPH2689, ColorOS 16): the user blocked the keep-alive's "Ready" channel. A call's standby, posted under the
 * keep-alive's shared id 4720, stayed after the call: Android drops every "Ready" post on a blocked channel, and nothing
 * else replaces a notice under an id the keep-alive still holds. With that channel blocked, the phone-call service posts
 * under its own id, so its own stopForeground removes the notice at the call's end.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveBlockedOwnIdTest {

    private val app: Context = ApplicationProvider.getApplicationContext()
    private val nm: NotificationManager get() = app.getSystemService(NotificationManager::class.java)
    private val cls = RecordingForegroundService::class.java

    @Before
    fun setUp() {
        SharedStatusNotice.resetForTest()
        AppPreferences(app).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(app).setVoipRecordingEnabled(false)
        mockkObject(RecorderBackend)
        every { RecorderBackend.ensureRunning(any(), any(), any()) } returns false
        mockkObject(AdbShell)
        every { AdbShell.ensureConnected(any()) } returns false
    }

    @After
    fun tearDown() {
        SharedStatusNotice.resetForTest()
        unmockkAll()
    }

    private fun keepAliveChannel(importance: Int) {
        nm.deleteNotificationChannel(DaemonKeepAliveService.CHANNEL_ID)
        nm.createNotificationChannel(NotificationChannel(DaemonKeepAliveService.CHANNEL_ID, "Ready", importance))
    }

    private fun standby(service: RecordingForegroundService) {
        service.onStartCommand(Intent(app, cls).apply {
            action = RecordingForegroundService.ACTION_STANDBY
            putExtra(RecordingForegroundService.EXTRA_QUIET_STANDBY, true)
            putExtra(RecordingMetadata.EXTRA_METADATA, RecordingMetadata("+15555550123", RecordingDirection.INCOMING))
        }, 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun stop(service: RecordingForegroundService) {
        service.onStartCommand(Intent(app, cls).apply { action = RecordingForegroundService.ACTION_STOP_RECORDING }, 0, 2)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun log() = UsbDebuggingEvents.readForReport(app).orEmpty()

    /** The always-on lines are written on the service's IO thread: a bounded wait for [text] (the bound only ends a hang). */
    private fun awaitLog(text: String): String {
        repeat(LOG_WAIT_SLICES) {
            shadowOf(Looper.getMainLooper()).idle()
            if (log().contains(text)) return log()
            Thread.sleep(LOG_WAIT_SLICE_MS)
        }
        return log()
    }

    private companion object {
        const val LOG_WAIT_SLICES = 100
        const val LOG_WAIT_SLICE_MS = 20L
    }

    // --- through the real phone-call service ---

    @Test
    fun `with the keep-alive channel blocked the standby uses its own id and is gone after the call`() {
        keepAliveChannel(NotificationManager.IMPORTANCE_NONE)
        val service = Robolectric.buildService(cls).create().get()

        standby(service)

        val id = shadowOf(service).lastForegroundNotificationId
        assertEquals(RecordingNotificationHelper.SERVICE_NOTIFICATION_ID, id)
        assertTrue("a call is still known to be in progress", SharedStatusNotice.isHeldByRecording)
        assertNull("nothing for the keep-alive to post under 4720", SharedStatusNotice.heldNotification)
        assertTrue(log(), awaitLog("keep-alive channel is blocked").contains("keep-alive channel is blocked"))

        stop(service)

        assertTrue("the standby notice was removed", shadowOf(nm).allNotifications.none { it.channelId != DaemonKeepAliveService.CHANNEL_ID })
        assertTrue(shadowOf(service).isForegroundStopped)
        assertFalse(SharedStatusNotice.isHeldByRecording)
        assertTrue(log(), awaitLog("standby ended; its notice was removed (own id=true)").contains("standby ended; its notice was removed (own id=true)"))
    }

    @Test
    fun `with the keep-alive channel shown the standby still shares 4720`() {
        keepAliveChannel(NotificationManager.IMPORTANCE_MIN)
        val service = Robolectric.buildService(cls).create().get()

        standby(service)

        assertEquals(SharedStatusNotice.ID, shadowOf(service).lastForegroundNotificationId)
        assertTrue(SharedStatusNotice.isHeldBy(SharedStatusNotice.Owner.CARRIER))
        assertTrue("its notice is what the keep-alive posts meanwhile", SharedStatusNotice.heldNotification != null)
    }

    @Test
    fun `with no keep-alive channel at all the standby still shares 4720`() {
        nm.deleteNotificationChannel(DaemonKeepAliveService.CHANNEL_ID)
        val service = Robolectric.buildService(cls).create().get()

        standby(service)

        assertEquals(SharedStatusNotice.ID, shadowOf(service).lastForegroundNotificationId)
    }

    // --- the pure decision ---

    @Test
    fun `the decision table`() {
        val s = StatusNoticeSharing.Mode.SHARED
        val own = StatusNoticeSharing.Mode.OWN_ID
        val down = StatusNoticeSharing.Mode.STAND_DOWN
        // A start for an app call stands down, blocked or not.
        assertEquals(down, StatusNoticeSharing.decide(isStartRequest = true, voipCall = true, keepAliveBlocked = true, current = s))
        assertEquals(down, StatusNoticeSharing.decide(isStartRequest = true, voipCall = true, keepAliveBlocked = false, current = s))
        // A phone-call start: own id only when the keep-alive channel is blocked.
        assertEquals(own, StatusNoticeSharing.decide(isStartRequest = true, voipCall = false, keepAliveBlocked = true, current = s))
        assertEquals(s, StatusNoticeSharing.decide(isStartRequest = true, voipCall = false, keepAliveBlocked = false, current = own))
        // Any other post (standby): blocked → own id, but a stand-down instance stays one.
        assertEquals(own, StatusNoticeSharing.decide(isStartRequest = false, voipCall = false, keepAliveBlocked = true, current = s))
        assertEquals(down, StatusNoticeSharing.decide(isStartRequest = false, voipCall = false, keepAliveBlocked = true, current = down))
        assertEquals(s, StatusNoticeSharing.decide(isStartRequest = false, voipCall = false, keepAliveBlocked = false, current = s))
        assertEquals(own, StatusNoticeSharing.decide(isStartRequest = false, voipCall = false, keepAliveBlocked = false, current = own))
    }

    // --- the held-outside-the-id mark in SharedStatusNotice ---

    @Test
    fun `a call held outside the id counts as recorded, gives the keep-alive nothing to post, and its release tells both hooks`() {
        var released = 0
        var recordingsReleased = 0
        SharedStatusNotice.onReleased = { released++ }
        SharedStatusNotice.onRecordingsReleased = { recordingsReleased++ }

        SharedStatusNotice.holdOutsideId(SharedStatusNotice.Owner.CARRIER)

        assertTrue(SharedStatusNotice.isHeldByRecording)
        assertTrue(SharedStatusNotice.isHeldBy(SharedStatusNotice.Owner.CARRIER))
        assertNull(SharedStatusNotice.heldNotification)
        assertFalse("never stale while a call is on", SharedStatusNotice.isStale("recording_channel_quiet", DaemonKeepAliveService.CHANNEL_ID))
        assertEquals(0, released)

        SharedStatusNotice.release(SharedStatusNotice.Owner.CARRIER)
        SharedStatusNotice.release(SharedStatusNotice.Owner.CARRIER) // the stop path can run twice

        assertFalse(SharedStatusNotice.isHeldByRecording)
        assertEquals(1, released)
        assertEquals(1, recordingsReleased)
        SharedStatusNotice.onRecordingsReleased = null
    }

    @Test
    fun `moving a claim outside the id gives 4720 back to the keep-alive`() {
        var released = 0
        SharedStatusNotice.onReleased = { released++ }
        SharedStatusNotice.claim(SharedStatusNotice.Owner.CARRIER, NotificationCompat.Builder(app, "x").build())

        SharedStatusNotice.holdOutsideId(SharedStatusNotice.Owner.CARRIER)

        assertNull(SharedStatusNotice.heldNotification)
        assertTrue(SharedStatusNotice.isHeldByRecording)
        assertEquals(1, released)
    }

    @Test
    fun `a VoIP claim beside a carrier held outside the id is still what 4720 shows`() {
        val voip = NotificationCompat.Builder(app, "x").setContentTitle("app call").build()
        SharedStatusNotice.claim(SharedStatusNotice.Owner.VOIP, voip)
        SharedStatusNotice.holdOutsideId(SharedStatusNotice.Owner.CARRIER)

        SharedStatusNotice.release(SharedStatusNotice.Owner.CARRIER)

        assertEquals(voip, SharedStatusNotice.heldNotification)
        assertTrue(SharedStatusNotice.isHeldByRecording)
    }
}
