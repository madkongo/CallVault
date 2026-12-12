package com.baba.callvault.services.recording

import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.system.storage.FreeSpaceMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The app call's alert-budget key goes with every start that records nothing (W3-G12 §4.1, G12-C repair r1 H1). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppCallKeyWiringTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(app)

    @Before
    fun fresh() {
        CallKeys.resetForTest()
        ErrorNoticeRuns.forgetForTest()
        app.getSharedPreferences("cv_error_notice", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        app.getSystemService(NotificationManager::class.java).cancelAll()
        RecordingNotificationHelper.ensureChannels(app)
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        prefs.setRecordingState(RecordingState.ACTIVE)
    }

    @Test
    fun `a start that is not started leaves no key, so a free-space alert still alerts`() {
        prefs.setVoipRecordingEnabled(false)

        assertEquals(VoipRecordingCoordinator.StartResult.NOT_STARTED, VoipRecordingCoordinator.onCallStarted(app))

        assertNull(CallKeys.current(NoticeRoute.APP))
        assertTrue(FreeSpaceMonitor.postStorageNotice(app, R.string.storage_low_title, "low", true))
        val manager = app.getSystemService(NotificationManager::class.java)
        val notice = shadowOf(manager).getNotification(null, FreeSpaceMonitor.NOTIFICATION_ID)!!
        assertEquals(android.app.Notification.GROUP_ALERT_ALL, notice.groupAlertBehavior)
        assertTrue(CallKeys.tryAlert(null))
    }

    @Test
    fun `the master switch off leaves no key either`() {
        prefs.setRecordingState(RecordingState.STOPPED)

        VoipRecordingCoordinator.onCallStarted(app)

        assertNull(CallKeys.current(NoticeRoute.APP))
    }
}
