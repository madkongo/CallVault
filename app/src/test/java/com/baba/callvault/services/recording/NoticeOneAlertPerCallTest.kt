package com.baba.callvault.services.recording

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.system.storage.FreeSpaceMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** One alert per call on the error channel, both ways (W3-G12 §4.1, review L3 / R2-L3 / R3-L2). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NoticeOneAlertPerCallTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val shown get() = shadowOf(manager).allNotifications
    private var now = 1_700_000_000_000L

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
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun isLoud(n: Notification) = n.groupAlertBehavior == Notification.GROUP_ALERT_ALL && n.flags and Notification.FLAG_ONLY_ALERT_ONCE == 0
    private fun phone() = shadowOf(manager).getNotification("call:phone", RecordingNotificationHelper.ERROR_NOTIFICATION_ID)!!
    private fun storage(alerts: Boolean = true) = FreeSpaceMonitor.postStorageNotice(app, R.string.storage_low_title, "low", alerts)
    /** The free-space notice is always set to alert once; what the call's budget changes is whether it is silent. */
    private fun storageLoud() = storageNotice().groupAlertBehavior == Notification.GROUP_ALERT_ALL
    private fun storageNotice() = shadowOf(manager).getNotification(null, FreeSpaceMonitor.NOTIFICATION_ID)!!

    @Test
    fun `a mid-call daemon death then the end-of-call verdict - one alert, one slot, the other cause listed`() {
        CallKeys.begin(NoticeRoute.PHONE, now)
        val helper = RecordingNotificationHelper(app)
        helper.showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)
        assertTrue(isLoud(phone()))
        helper.showErrorNotice(R.string.carrier_call_side_lost, NoticeRoute.PHONE)

        assertEquals(1, shown.size)
        assertFalse("the second post of the call is silent", isLoud(phone()))
        val text = phone().extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertTrue(text, text.contains("Also:"))
    }

    @Test
    fun `a loud free-space post at call start makes the end-of-call notice silent`() {
        CallKeys.begin(NoticeRoute.PHONE, now)
        assertTrue(storage())
        assertTrue(storageLoud())

        RecordingNotificationHelper(app).showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)

        assertFalse("the call already alerted", isLoud(phone()))
    }

    @Test
    fun `an alerted end-of-call notice makes a later free-space post silent`() {
        CallKeys.begin(NoticeRoute.PHONE, now)
        RecordingNotificationHelper(app).showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)
        assertTrue(isLoud(phone()))

        assertTrue(storage())

        assertFalse(storageLoud())
    }

    @Test
    fun `a phone call and an app call at once keep their own alerts`() {
        CallKeys.begin(NoticeRoute.PHONE, now)
        CallKeys.begin(NoticeRoute.APP, now + 1)
        val helper = RecordingNotificationHelper(app)
        helper.showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)
        helper.showErrorNotice(R.string.voip_missed_not_ready, NoticeRoute.APP)

        assertTrue(isLoud(phone()))
        assertTrue(isLoud(shadowOf(manager).getNotification("call:app", RecordingNotificationHelper.ERROR_NOTIFICATION_ID)!!))
    }

    @Test
    fun `a free-space post between the end of the call and its notice still counts against that call`() {
        CallKeys.begin(NoticeRoute.PHONE, now) // IDLE does not remove the key; only the end notice does
        assertTrue(storage())

        RecordingNotificationHelper(app).showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)
        assertFalse(isLoud(phone()))

        CallKeys.end(NoticeRoute.PHONE)
        assertTrue("with no live call a free-space post alerts as it does today", storage())
        assertTrue(storageLoud())
    }

    @Test
    fun `a refresh of a notice already up never uses the call's alert`() {
        CallKeys.begin(NoticeRoute.PHONE, now)
        storage(alerts = false)
        RecordingNotificationHelper(app).showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)
        assertTrue(isLoud(phone()))
    }

    @Test
    fun `with no live call every post alerts as today`() {
        RecordingNotificationHelper(app).showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)
        assertTrue(isLoud(phone()))
        assertTrue(storage())
        assertTrue(storageLoud())
    }

    @Test
    fun `a first notice the call's budget silenced leaves the next call's same cause loud`() {
        CallKeys.begin(NoticeRoute.PHONE, now)
        assertTrue(storage()) // the call's one alert is spent on free space
        val helper = RecordingNotificationHelper(app)
        helper.showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)
        assertFalse("the budget silenced it", isLoud(phone()))

        CallKeys.end(NoticeRoute.PHONE)
        now += 60_000
        CallKeys.begin(NoticeRoute.PHONE, now)
        helper.showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)

        assertTrue("nobody was alerted about this cause yet", isLoud(phone()))
    }

    @Test
    fun `a notify that fails does not spend the call's alert`() {
        CallKeys.begin(NoticeRoute.PHONE, now)
        val real = app.getSystemService(NotificationManager::class.java)
        val failing = io.mockk.spyk(real)
        io.mockk.every { failing.notify(any<String>(), any<Int>(), any<Notification>()) } throws SecurityException("refused")
        val context = object : android.content.ContextWrapper(app) {
            override fun getApplicationContext() = this
            override fun getSystemService(name: String): Any? = if (name == android.content.Context.NOTIFICATION_SERVICE) failing else super.getSystemService(name)
        }

        runCatching { RecordingNotificationHelper(context).showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE) }

        assertTrue("the call can still alert", CallKeys.mayAlert(NoticeRoute.PHONE))
        assertTrue(storage())
        assertTrue(storageLoud())
    }
}
