package com.baba.callvault.services.recording

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.health.CallOutcome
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The §4.1 tables through the real notice helper, the real saved run and a fake NotificationManager (Robolectric): the builder flags of
 * each row, a process restart in the middle, a swipe on a cold start, a damaged state and the clear by a later verified call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ErrorNoticeRunsTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private var now = 1_700_000_000_000L
    private val phoneTag = "call:phone"

    @Before
    fun fresh() {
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
    fun restoreClock() {
        RecordingNotificationHelper.clockForTest = null
        writesLanded()
    }

    /** The saved run is written by a coroutine on the process scope: wait for the last write before a "restart". */
    private fun writesLanded() = kotlinx.coroutines.runBlocking { ErrorNoticeRuns.lastWriteForTest()?.join() }

    private fun notice(): Notification? = shadowOf(manager).getNotification(phoneTag, RecordingNotificationHelper.ERROR_NOTIFICATION_ID)

    private fun isLoud(n: Notification) = n.groupAlertBehavior == Notification.GROUP_ALERT_ALL && n.flags and Notification.FLAG_ONLY_ALERT_ONCE == 0

    private fun text(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()

    /** One call: it starts (a key), its notice is posted, a minute passes. */
    private fun call(res: Int): Notification {
        now += 60_000
        CallKeys.begin(NoticeRoute.PHONE, now)
        RecordingNotificationHelper(app).showErrorNotice(res, NoticeRoute.PHONE)
        return notice()!!
    }

    @Test
    fun `the first notice alerts, stays until swiped and opens Home`() {
        val n = call(R.string.recording_error_daemon_died)

        assertTrue(isLoud(n))
        assertEquals(0, n.flags and Notification.FLAG_AUTO_CANCEL)
        assertEquals(0L, n.timeoutAfter)
        assertNotNull(n.contentIntent)
        assertNotNull("a swipe is heard", n.deleteIntent)
        assertTrue("the text names the call's time", text(n).contains("Call at"))
        assertFalse("never an exception message", text(n).contains("Exception"))
    }

    @Test
    fun `the same problem on the next calls updates one notice silently, with the since line`() {
        call(R.string.recording_error_daemon_died)
        val second = call(R.string.recording_error_daemon_died)

        assertEquals("one slot", 1, shadowOf(manager).allNotifications.size)
        assertFalse(isLoud(second))
        assertTrue(text(second).contains("Same problem on every call since"))
    }

    @Test
    fun `five silent repeats and the next one alerts again`() {
        call(R.string.recording_error_daemon_died)
        repeat(5) { assertFalse("silent repeat ${it + 1}", isLoud(call(R.string.recording_error_daemon_died))) }
        assertTrue("the sixth repeat is a reminder", isLoud(call(R.string.recording_error_daemon_died)))
    }

    @Test
    fun `a day later the same problem alerts again`() {
        call(R.string.recording_error_daemon_died)
        now += NoticeFold.DAY_MS
        assertTrue(isLoud(call(R.string.recording_error_daemon_died)))
    }

    @Test
    fun `alternating causes alert only for the first of each`() {
        val loud = listOf(
            R.string.recording_error_daemon_died, R.string.recording_error_start_failed,
            R.string.recording_error_daemon_died, R.string.recording_error_start_failed,
        ).map { isLoud(call(it)) }

        assertEquals(listOf(true, true, false, false), loud)
    }

    @Test
    fun `a worse problem alerts at once`() {
        call(R.string.wifi_call_far_unknown)
        assertTrue(isLoud(call(R.string.recording_error_daemon_died)))
    }

    @Test
    fun `the run survives a process restart - a repeat after it is still silent`() {
        call(R.string.recording_error_daemon_died)
        writesLanded()
        ErrorNoticeRuns.forgetForTest() // the process died; nothing is in memory

        assertFalse(isLoud(call(R.string.recording_error_daemon_died)))
    }

    @Test
    fun `a swipe on a cold start makes the next failure alert, and warm-up does not undo it`() {
        call(R.string.recording_error_daemon_died)
        writesLanded()
        ErrorNoticeRuns.forgetForTest()

        ErrorNoticeRuns.markSwiped(app, NoticeRoute.PHONE) // loads the state itself
        ErrorNoticeRuns.warm(app) // must not overwrite the mark

        assertTrue(isLoud(call(R.string.recording_error_daemon_died)))
    }

    @Test
    fun `damaged saved state alerts like a first notice`() {
        app.getSharedPreferences("cv_error_notice", android.content.Context.MODE_PRIVATE).edit().putString("PHONE", "v1|garbage").commit()
        assertTrue(isLoud(call(R.string.recording_error_daemon_died)))
    }

    @Test
    fun `the phone and the app route keep separate runs and slots`() {
        call(R.string.recording_error_daemon_died)
        CallKeys.begin(NoticeRoute.APP, now + 1)
        RecordingNotificationHelper(app).showErrorNotice(R.string.voip_missed_not_ready, NoticeRoute.APP)

        assertEquals(2, shadowOf(manager).allNotifications.size)
        assertNotNull(shadowOf(manager).getNotification("call:app", RecordingNotificationHelper.ERROR_NOTIFICATION_ID))
    }

    @Test
    fun `a later verified call takes the notice down, its own call does not`() {
        call(R.string.recording_error_daemon_died)
        // The same call's own outcome never clears the notice it raised.
        assertFalse(NoticeClearing.afterOutcome(app, NoticeRoute.PHONE, CallOutcome.Verified))
        assertNotNull(notice())

        now += 60_000
        CallKeys.begin(NoticeRoute.PHONE, now) // the next call
        assertTrue(NoticeClearing.afterOutcome(app, NoticeRoute.PHONE, CallOutcome.Verified))
        assertNull(notice())
        assertNull(ErrorNoticeRuns.current(app, NoticeRoute.PHONE))
        assertTrue("the next failure alerts like a first one", isLoud(call(R.string.recording_error_daemon_died)))
    }

    @Test
    fun `an unfinalised call clears nothing`() {
        call(R.string.recording_error_daemon_died)
        CallKeys.begin(NoticeRoute.PHONE, now + 1)
        val unfinalised = CallOutcome.Unverified(com.baba.callvault.data.health.UnverifiedReason.FINISH_UNFINALISED)
        assertFalse(NoticeClearing.afterOutcome(app, NoticeRoute.PHONE, unfinalised))
        assertNotNull(notice())
    }

    @Test
    fun `a minor cause on a route keeps a quiet clear-on-tap notice`() {
        val n = call(R.string.wifi_call_far_unknown)
        assertTrue(n.flags and Notification.FLAG_AUTO_CANCEL != 0)
        assertEquals(RecordingNotificationHelper.ERROR_TIMEOUT_MS, n.timeoutAfter)
    }
}
