package com.baba.callvault.system.interop

import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.transcripts.LibraryRowActions
import com.baba.callvault.data.transcripts.LibraryTextDeleter
import com.baba.callvault.services.recording.RecordingNotificationHelper
import com.baba.callvault.testing.IsolatedDbRule
import org.junit.Rule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * R5-L2 and #476: the "text file kept" notice is a notification (a toast is missed with the screen off), and a text delete says that
 * the copy in Drive keeps the deleted words until the next sync when Drive syncs daily or weekly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TextFileKeptNoticeTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val prefs get() = AppPreferences(app)

    @Before
    fun fresh() {
        manager.cancelAll()
        RecordingNotificationHelper.resetEnsuredForTest()
    }

    @Test
    fun `the default teller posts a notification with its own title, not a toast`() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)

        SidecarMarkCheckWorker.teller(app, R.string.library_text_file_kept)

        val n = shadowOf(manager).getNotification("text-file-kept", RecordingNotificationHelper.ERROR_NOTIFICATION_ID)
        assertNotNull(n)
        assertEquals(app.getString(R.string.library_text_file_kept_title), n.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
        assertEquals(app.getString(R.string.library_text_file_kept), n.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT).toString())
        assertTrue("clears on a tap", n.flags and android.app.Notification.FLAG_AUTO_CANCEL != 0)
    }

    private fun result(deleted: List<String>) = LibraryTextDeleter.BatchResult(1L, LibraryRowActions.Page.Transcripts, deleted, emptyList(), sidecarsPending = 0)

    private fun message(deleted: List<String> = listOf("a.ogg")) = com.baba.callvault.ui.screens.textDeleteMessage(app, result(deleted))

    private val driveNote get() = app.getString(R.string.library_text_drive_keeps_until_sync)

    @Test
    fun `the delete says the Drive copy keeps the words when Drive syncs daily or weekly`() {
        prefs.setWriteTranscriptSidecarEnabled(true)
        prefs.setStorageTarget(StorageTarget.BOTH)
        prefs.setSyncScheduleMode(SyncScheduleMode.DAILY)
        assertTrue(message().contains(driveNote))
        prefs.setSyncScheduleMode(SyncScheduleMode.WEEKLY)
        assertTrue(message().contains(driveNote))
    }

    @Test
    fun `it says nothing when sync is immediate, Drive is off, the text file is off or nothing was deleted`() {
        prefs.setWriteTranscriptSidecarEnabled(true)
        prefs.setStorageTarget(StorageTarget.BOTH)
        prefs.setSyncScheduleMode(SyncScheduleMode.IMMEDIATE)
        assertFalse(message().contains(driveNote))

        prefs.setSyncScheduleMode(SyncScheduleMode.DAILY)
        prefs.setStorageTarget(StorageTarget.LOCAL)
        assertFalse(message().contains(driveNote))

        prefs.setStorageTarget(StorageTarget.DRIVE)
        prefs.setWriteTranscriptSidecarEnabled(false)
        assertFalse(message().contains(driveNote))

        prefs.setWriteTranscriptSidecarEnabled(true)
        assertFalse("nothing deleted, nothing to say", message(emptyList()).contains(driveNote))
    }
}
