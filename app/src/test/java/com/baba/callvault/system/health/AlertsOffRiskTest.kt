package com.baba.callvault.system.health

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.system.health.ChannelState.AlertsOff
import com.baba.callvault.system.health.ChannelState.Snapshot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Every row of the W3-G12 §4.2 table, through the one reader and into the risk reasons. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlertsOffRiskTest {

    private val ok = Snapshot(true, NotificationManager.IMPORTANCE_HIGH, NotificationManager.IMPORTANCE_DEFAULT, NotificationManager.IMPORTANCE_HIGH, groupBlocked = false)

    @After
    fun clear() {
        ChannelState.readerOverride = null
    }

    @Test
    fun `an error or health channel at NONE holds`() {
        assertEquals(AlertsOff.HOLDS, ChannelState.alertsOff(ok.copy(errorImportance = NotificationManager.IMPORTANCE_NONE)))
        assertEquals(AlertsOff.HOLDS, ChannelState.alertsOff(ok.copy(healthImportance = NotificationManager.IMPORTANCE_NONE)))
    }

    @Test
    fun `a blocked group holds`() {
        assertEquals(AlertsOff.HOLDS, ChannelState.alertsOff(ok.copy(groupBlocked = true)))
    }

    @Test
    fun `app notifications off is the other reason - no double reason`() {
        assertEquals(AlertsOff.NOT_HOLDING, ChannelState.alertsOff(ok.copy(appNotificationsEnabled = false, errorImportance = NotificationManager.IMPORTANCE_NONE)))
    }

    @Test
    fun `a silenced channel is not blocked`() {
        assertEquals(AlertsOff.NOT_HOLDING, ChannelState.alertsOff(ok.copy(errorImportance = NotificationManager.IMPORTANCE_LOW)))
        assertEquals(AlertsOff.NOT_HOLDING, ChannelState.alertsOff(ok.copy(errorImportance = NotificationManager.IMPORTANCE_MIN)))
    }

    @Test
    fun `a missing channel does not hold and is named`() {
        val missing = ok.copy(errorImportance = null)
        assertEquals(AlertsOff.NOT_HOLDING, ChannelState.alertsOff(missing))
        assertEquals(listOf(ChannelState.AlertChannel.ERROR), ChannelState.missing(missing))
        assertEquals(listOf(ChannelState.AlertChannel.ERROR, ChannelState.AlertChannel.HEALTH), ChannelState.missing(ok.copy(errorImportance = null, healthImportance = null)))
    }

    @Test
    fun `a real phone reading - a blocked error channel holds, an open one does not`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        com.baba.callvault.services.recording.RecordingNotificationHelper.resetEnsuredForTest()
        com.baba.callvault.services.recording.RecordingNotificationHelper.ensureChannels(app)
        assertEquals(AlertsOff.NOT_HOLDING, ChannelState.read(app).alertsOff)

        val manager = app.getSystemService(NotificationManager::class.java)
        // As the user would have left it: the same channel, blocked.
        manager.deleteNotificationChannel(com.baba.callvault.services.recording.RecordingNotificationHelper.CHANNEL_ID_ERROR)
        manager.createNotificationChannel(
            android.app.NotificationChannel(
                com.baba.callvault.services.recording.RecordingNotificationHelper.CHANNEL_ID_ERROR, "x", NotificationManager.IMPORTANCE_NONE,
            ),
        )
        assertEquals(AlertsOff.HOLDS, ChannelState.read(app).alertsOff)
    }

    @Test
    fun `the reason holds on the card and in the notice when the reading says so, and a failed read is unknown not holding`() {
        val holds = RecordingRiskReasons.Reading(false, false, false, false, alertsOff = true)
        assertTrue(RiskReason.ALERTS_OFF in RecordingRiskReasons.fromReading(holds))
        assertTrue(RiskReason.ALERTS_OFF.inNotice)
        assertTrue(RiskReason.ALERTS_OFF in RecordingRiskReasons.forNotice(RecordingRiskReasons.fromReading(holds)))

        val unknown = holds.copy(alertsOff = null)
        assertFalse(RiskReason.ALERTS_OFF in RecordingRiskReasons.fromReading(unknown))
        assertTrue(RiskReason.ALERTS_OFF in RecordingRiskReasons.unknownForNotice(unknown))
        // Posted before and now unreadable: the card keeps it, marked unchecked; never posted: not shown.
        assertTrue(RiskReason.ALERTS_OFF in RecordingRiskReasons.forCard(unknown, setOf(RiskReason.ALERTS_OFF)).unchecked)
        assertFalse(RiskReason.ALERTS_OFF in RecordingRiskReasons.forCard(unknown, emptySet()).reasons)
    }

    @Test
    fun `the live read is a tri-state through the risk reading`() {
        val app: Context = ApplicationProvider.getApplicationContext()
        ChannelState.readerOverride = { ChannelState.Reading(AlertsOff.HOLDS, null, emptyList()) }
        assertEquals(true, RecordingRiskReasons.readRaw(app).alertsOff)
        ChannelState.readerOverride = { ChannelState.Reading(AlertsOff.NOT_HOLDING, null, emptyList()) }
        assertEquals(false, RecordingRiskReasons.readRaw(app).alertsOff)
        ChannelState.readerOverride = { ChannelState.Reading(AlertsOff.UNKNOWN, null, emptyList(), IllegalStateException("x")) }
        assertEquals(null, RecordingRiskReasons.readRaw(app).alertsOff)
    }

    @Test
    fun `the fix opens the blocked channel's own page`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val blocked = Snapshot(true, NotificationManager.IMPORTANCE_NONE, NotificationManager.IMPORTANCE_DEFAULT, NotificationManager.IMPORTANCE_HIGH, false)
        ChannelState.readerOverride = { ChannelState.Reading(AlertsOff.HOLDS, blocked, emptyList()) }
        val intent = RecordingRiskReasons.fixIntent(app, RiskReason.ALERTS_OFF)
        assertEquals(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, intent.action)
        assertEquals("recording_channel_error", intent.getStringExtra(android.provider.Settings.EXTRA_CHANNEL_ID))

        ChannelState.readerOverride = { ChannelState.Reading(AlertsOff.HOLDS, blocked.copy(errorImportance = NotificationManager.IMPORTANCE_HIGH, groupBlocked = true), emptyList()) }
        assertEquals(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS, RecordingRiskReasons.fixIntent(app, RiskReason.ALERTS_OFF).action)
    }
}
