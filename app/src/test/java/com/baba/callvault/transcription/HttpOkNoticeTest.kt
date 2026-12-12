/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.transcription.cloud.CloudError
import com.baba.callvault.ui.common.HttpOkPlace
import com.baba.callvault.ui.navigation.NotificationDestination
import com.baba.callvault.ui.screens.failureCauseLabelOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * General r1 M1 (W3-G13 §16.5): a send that waits for the http OK is told by its own notice and its row, both naming the real
 * place the OK is given, and the notice's tap goes there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HttpOkNoticeTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager get() = shadowOf(context.getSystemService(NotificationManager::class.java))
    private val place = "Settings → Transcription and summaries → Where to transcribe → Custom (advanced)"

    @Before
    fun grant() {
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        context.getSystemService(NotificationManager::class.java).cancelAll()
    }

    private fun text(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    @Test
    fun `the place is the screens' own labels`() {
        assertEquals(place, HttpOkPlace.path(context::getString))
    }

    @Test
    fun `the notice says where the OK is given, and its tap opens it there`() = runBlocking {
        TranscriptNotifier.announce(context, "20261128_101010.000+0200_in_a.ogg", TranscriptNotice.Outcome.FailedNeedsHttpOk)

        val n = manager.getNotification(TranscriptNotifier.ID_HTTP_OK)!!
        assertTrue(text(n), text(n).contains(place))
        assertEquals(NotificationDestination.HttpOk.key, shadowOf(n.contentIntent).savedIntent.getStringExtra(NotificationDestination.EXTRA))
        assertNull("not told as a failure to retry", manager.getNotification(TranscriptNotifier.ID_FAILED))
    }

    @Test
    fun `the OK clears the notice`() = runBlocking {
        TranscriptNotifier.announce(context, "20261128_101010.000+0200_in_a.ogg", TranscriptNotice.Outcome.FailedNeedsHttpOk)

        HttpOkRequeue.afterOk(context)

        assertNull(manager.getNotification(TranscriptNotifier.ID_HTTP_OK))
    }

    @Test
    fun `the row says it waits for the OK, and where`() {
        val row = TranscriptEntry("a.ogg", TranscriptState.FAILED, errorMessage = CloudError.HTTP_OK_NEEDED)

        assertEquals(R.string.g13a_http_ok_row, failureCauseLabelOf(row))
        assertTrue(context.getString(R.string.g13a_http_ok_row, place).endsWith(place))
    }
}
