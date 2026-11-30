package com.baba.callvault.services.recording

import android.app.NotificationManager
import com.baba.callvault.services.recording.BuzzGate.Inputs
import com.baba.callvault.services.recording.BuzzGate.Skip
import com.baba.callvault.services.recording.BuzzGate.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Every row of the W3-G12 §4.3 table, in order, and the usage per kind (#394). */
class BuzzGateTest {

    private val open = Inputs(
        vibrationEnabled = true, appNotificationsEnabled = true, channelImportance = NotificationManager.IMPORTANCE_HIGH,
        groupBlocked = false, interruptionFilter = NotificationManager.INTERRUPTION_FILTER_ALL,
    )

    @Test
    fun `an open channel buzzes`() = assertEquals(Verdict.Buzz, BuzzGate.decide(open))

    @Test
    fun `the in-app switch off is no buzz`() = assertEquals(Verdict.Quiet(Skip.SWITCH_OFF), BuzzGate.decide(open.copy(vibrationEnabled = false)))

    @Test
    fun `app notifications off is no buzz`() = assertEquals(Verdict.Quiet(Skip.NOTIFICATIONS_OFF), BuzzGate.decide(open.copy(appNotificationsEnabled = false)))

    @Test
    fun `a silenced, blocked or missing channel is no buzz`() {
        listOf(NotificationManager.IMPORTANCE_LOW, NotificationManager.IMPORTANCE_MIN, NotificationManager.IMPORTANCE_NONE, null).forEach {
            assertEquals("importance $it", Verdict.Quiet(Skip.CHANNEL_QUIET), BuzzGate.decide(open.copy(channelImportance = it)))
        }
        assertEquals(Verdict.Buzz, BuzzGate.decide(open.copy(channelImportance = NotificationManager.IMPORTANCE_DEFAULT)))
    }

    @Test
    fun `a blocked group is no buzz`() = assertEquals(Verdict.Quiet(Skip.GROUP_BLOCKED), BuzzGate.decide(open.copy(groupBlocked = true)))

    @Test
    fun `Do Not Disturb of any kind is no buzz`() {
        listOf(
            NotificationManager.INTERRUPTION_FILTER_NONE, NotificationManager.INTERRUPTION_FILTER_PRIORITY,
            NotificationManager.INTERRUPTION_FILTER_ALARMS, NotificationManager.INTERRUPTION_FILTER_UNKNOWN,
        ).forEach { assertEquals("filter $it", Verdict.Quiet(Skip.DO_NOT_DISTURB), BuzzGate.decide(open.copy(interruptionFilter = it))) }
    }

    @Test
    fun `the checks run in the table's order`() {
        val everything = open.copy(vibrationEnabled = false, appNotificationsEnabled = false, channelImportance = null, groupBlocked = true, interruptionFilter = NotificationManager.INTERRUPTION_FILTER_NONE)
        assertEquals(Verdict.Quiet(Skip.SWITCH_OFF), BuzzGate.decide(everything))
        assertEquals(Verdict.Quiet(Skip.NOTIFICATIONS_OFF), BuzzGate.decide(everything.copy(vibrationEnabled = true)))
        assertEquals(Verdict.Quiet(Skip.CHANNEL_QUIET), BuzzGate.decide(everything.copy(vibrationEnabled = true, appNotificationsEnabled = true)))
    }

    @Test
    fun `an error obeys the error channel and a state change the service channel`() {
        assertEquals("recording_channel_error", BuzzGate.channelOf(BuzzKind.ERROR))
        assertEquals("recording_channel_service", BuzzGate.channelOf(BuzzKind.STATE_CHANGE))
    }

    @Test
    fun `the usage per kind - notification for an error, communication request for a state change`() {
        assertEquals(android.os.VibrationAttributes.USAGE_NOTIFICATION, BuzzGate.vibrationUsage(BuzzKind.ERROR))
        assertEquals(android.os.VibrationAttributes.USAGE_COMMUNICATION_REQUEST, BuzzGate.vibrationUsage(BuzzKind.STATE_CHANGE))
        assertEquals(android.media.AudioAttributes.USAGE_NOTIFICATION, BuzzGate.audioUsage(BuzzKind.ERROR))
        assertEquals(android.media.AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST, BuzzGate.audioUsage(BuzzKind.STATE_CHANGE))
        assertNotEquals(BuzzGate.vibrationUsage(BuzzKind.ERROR), BuzzGate.vibrationUsage(BuzzKind.STATE_CHANGE))
    }
}
