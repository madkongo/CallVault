/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.cloud.CloudError
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * General r1 M1 (W3-G13 §16.5): the user's http OK queues again exactly the recordings that waited for it, through the real
 * DAO and the real scheduler, once each however often the OK is given.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HttpOkRequeueTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = TranscriptDatabase.get(context).transcriptDao()
    private val names = listOf(WAITING, WAITING_TOO, OTHER_FAILURE, DONE)

    @Before
    fun setUp() = runBlocking {
        QueueTestKit.reset(context, rows = names)
        QueueTestKit.startWorkManager(workManagerRule, QueueTestKit.Script())
        dao.upsertTranscript(TranscriptEntry(WAITING, TranscriptState.FAILED, errorMessage = CloudError.HTTP_OK_NEEDED))
        dao.upsertTranscript(TranscriptEntry(WAITING_TOO, TranscriptState.FAILED, errorMessage = CloudError.HTTP_OK_NEEDED))
        dao.upsertTranscript(TranscriptEntry(OTHER_FAILURE, TranscriptState.FAILED, errorMessage = "decode failed"))
        dao.upsertTranscript(TranscriptEntry(DONE, TranscriptState.DONE))
    }

    @After
    fun tearDown() = QueueTestKit.reset(context, rows = names)

    @Test
    fun `the OK queues again only the recordings waiting for it`() = runBlocking {
        assertEquals(2, HttpOkRequeue.afterOk(context))

        assertEquals(TranscriptState.QUEUED, dao.findTranscript(WAITING)!!.state)
        assertNull(dao.findTranscript(WAITING)!!.errorMessage)
        assertEquals(TranscriptState.QUEUED, dao.findTranscript(WAITING_TOO)!!.state)
        assertEquals(1, QueueTestKit.tapInfos(context, WAITING).size)
        assertEquals(1, QueueTestKit.tapInfos(context, WAITING_TOO).size)
        assertEquals(TranscriptState.FAILED, dao.findTranscript(OTHER_FAILURE)!!.state)
        assertEquals(0, QueueTestKit.tapInfos(context, OTHER_FAILURE).size)
        assertEquals(0, QueueTestKit.tapInfos(context, DONE).size)
    }

    @Test
    fun `a second OK queues nothing twice`() = runBlocking {
        HttpOkRequeue.afterOk(context)

        assertEquals(0, HttpOkRequeue.afterOk(context))
        assertEquals(1, QueueTestKit.tapInfos(context, WAITING).size)
        assertEquals(1, QueueTestKit.tapInfos(context, WAITING_TOO).size)
    }

    @Test
    fun `the conditional flip moves a waiting row once, and never a row with another cause`() = runBlocking {
        assertEquals(1, dao.requeueIfFailedWith(WAITING, CloudError.HTTP_OK_NEEDED, 1L))
        assertEquals(0, dao.requeueIfFailedWith(WAITING, CloudError.HTTP_OK_NEEDED, 2L))
        assertEquals(0, dao.requeueIfFailedWith(OTHER_FAILURE, CloudError.HTTP_OK_NEEDED, 3L))
        assertEquals(TranscriptState.FAILED, dao.findTranscript(OTHER_FAILURE)!!.state)
        assertEquals(0, dao.requeueIfFailedWith(DONE, CloudError.HTTP_OK_NEEDED, 4L))
        assertEquals(TranscriptState.DONE, dao.findTranscript(DONE)!!.state)
    }

    @Test
    fun `the re-queue is said on the always-on log, as a count`() = runBlocking {
        HttpOkRequeue.afterOk(context)

        assertEquals(true, QueueTestKit.timeline(context).contains("queued again after the http OK (2)"))
    }

    private companion object {
        const val WAITING = "20261128_101010.000+0200_in_a.ogg"
        const val WAITING_TOO = "20261128_111010.000+0200_in_b.ogg"
        const val OTHER_FAILURE = "20261128_121010.000+0200_in_c.ogg"
        const val DONE = "20261128_131010.000+0200_in_d.ogg"
    }
}
