package com.baba.callvault.services.recording

import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallDecisionJournal
import com.baba.callvault.system.health.ChannelState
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
import java.io.File

/** What the notice path writes to the always-on decisions file: the post line per notice, the blocked-channel line, the buzz-state line. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NoticeLinesTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val now = 1_700_000_000_123L

    @Before
    fun fresh() {
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "call_decisions.txt").delete()
        ErrorNoticeRuns.forgetForTest()
        CallKeys.resetForTest()
        app.getSharedPreferences("cv_error_notice", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        manager.cancelAll()
        RecordingNotificationHelper.clockForTest = { now }
        RecordingNotificationHelper.resetErrorHistoryForTest()
        RecordingNotificationHelper.resetEnsuredForTest()
        RecordingNotificationHelper.ensureChannels(app)
    }

    @After
    fun tearDown() {
        RecordingNotificationHelper.clockForTest = null
        BuzzGate.readerOverride = null
        ChannelState.readerOverride = null
        AlwaysOnWriter.resetForTest()
    }

    private fun lines(): String {
        AlwaysOnWriter.flush(5_000L)
        return CallDecisionJournal.readForReport(app).orEmpty()
    }

    @Test
    fun `a post writes route, cause, loud or silent, why, run and the call time - and the call time survives the redactor`() {
        CallKeys.begin(NoticeRoute.PHONE, now)
        RecordingNotificationHelper(app).showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)
        val text = lines()

        assertTrue(text, text.contains("notice: PHONE DAEMON_DIED loud (first) run=1 callAt=$now"))
        assertFalse("never the notice's words", text.contains("daemon stopped"))
    }

    @Test
    fun `a silent repeat says silent and why`() {
        CallKeys.begin(NoticeRoute.PHONE, now)
        RecordingNotificationHelper(app).showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)
        CallKeys.begin(NoticeRoute.PHONE, now + 100_000)
        RecordingNotificationHelper(app).showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)

        assertTrue(lines().contains("silent (same-cause-quiet) run=2"))
    }

    @Test
    fun `a blocked alert channel is posted as usual, said NOT SHOWN, and the risk is announced once`() {
        ChannelState.readerOverride = { ChannelState.Reading(ChannelState.AlertsOff.HOLDS, null, emptyList()) }
        val helper = RecordingNotificationHelper(app)
        CallKeys.begin(NoticeRoute.PHONE, now)
        helper.showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)
        CallKeys.begin(NoticeRoute.PHONE, now + 5)
        helper.showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)

        // The risk notice the announcement may post (on the health channel, from another thread) is not this test's business.
        assertTrue("posted as usual: Android drops it", shadowOf(manager).getNotification("call:phone", RecordingNotificationHelper.ERROR_NOTIFICATION_ID) != null)
        val text = lines()
        assertEquals(2, Regex("NOT SHOWN \\(channel blocked\\)").findAll(text).count())
    }

    @Test
    fun `a missing alert channel is made again and named`() {
        ChannelState.readerOverride = {
            ChannelState.Reading(ChannelState.AlertsOff.NOT_HOLDING, null, listOf(ChannelState.AlertChannel.ERROR))
        }
        RecordingNotificationHelper(app).showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)
        assertTrue(lines().contains("the alert channel ERROR is missing; created again"))
    }

    @Test
    fun `an unreadable channel state skips the buzz, posts the notice and says so once per change`() {
        BuzzGate.readerOverride = { _, _ -> BuzzGate.Verdict.Unreadable(IllegalStateException("x")) }
        val helper = RecordingNotificationHelper(app)
        CallKeys.begin(NoticeRoute.PHONE, now)
        helper.showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)
        CallKeys.begin(NoticeRoute.PHONE, now + 400_000_000L)
        helper.showErrorNotice(R.string.recording_error_start_failed, NoticeRoute.PHONE)

        assertEquals(1, shadowOf(manager).allNotifications.size)
        assertEquals(1, Regex("buzz skipped: channel state unreadable \\(IllegalStateException\\)").findAll(lines()).count())
    }

    @Test
    fun `Do Not Disturb or a silenced channel is posted, and the line says silent with the reason`() {
        BuzzGate.readerOverride = { _, _ -> BuzzGate.Verdict.Quiet(BuzzGate.Skip.DO_NOT_DISTURB) }
        CallKeys.begin(NoticeRoute.PHONE, now)
        RecordingNotificationHelper(app).showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)

        assertEquals(1, shadowOf(manager).allNotifications.size)
        assertTrue(lines().contains("silent (dnd)"))
    }

    @Test
    fun `a cleared run says so`() {
        CallKeys.begin(NoticeRoute.PHONE, now)
        RecordingNotificationHelper(app).showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)
        CallKeys.begin(NoticeRoute.PHONE, now + 10)
        NoticeClearing.afterOutcome(app, NoticeRoute.PHONE, com.baba.callvault.data.health.CallOutcome.Verified)
        assertTrue(lines().contains("notice: PHONE cleared by a verified call"))
    }
}
