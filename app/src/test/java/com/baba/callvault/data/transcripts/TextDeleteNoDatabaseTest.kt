/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.interop.TextSidecarRefresh
import com.baba.callvault.transcription.DeleteStamps
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G11-A2 §8 L1 ("startup on a phone without `transcripts.db` creates no database") and G10's StampCheckTest row "no transcript
 * DB → `requestSeq` 0 and no database is created": every A2 entry point on a phone that never transcribed. The process-wide
 * database instance and file are cleared first (as LibraryCountsUntouchedDatabaseTest does), whatever ran before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TextDeleteNoDatabaseTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val enqueued = mutableListOf<Any>()

    @Before
    fun forgetAnyDatabase() {
        val instance = TranscriptDatabase::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }
        (instance.get(null) as? TranscriptDatabase)?.close()
        instance.set(null, null)
        context.getDatabasePath("transcripts.db").delete()
        DeleteStamps.reader = DeleteStamps.RoomReader
        LibraryTextDeleter.enqueueWorker = { _, policy -> enqueued += policy }
    }

    @After
    fun tearDown() = TextDeleteTestKit.reset(context)

    @Test
    fun `review r1 L5 - the notice picks up a database created after the page opened`() = runBlocking {
        TextSidecarRefresh.tickMs = 20L
        TextSidecarRefresh.clock = { 10_000_000L }
        val counted = async { withTimeout(10_000) { TextSidecarRefresh.staleCount(context).first { it == 1 } } }
        delay(100) // the page is showing 0; then the first transcription creates the database, and a delete marks a file
        TranscriptDatabase.get(context).textDeleteDao().markDirty("a.ogg", 1L)

        assertEquals(1, counted.await())
    }

    @Test
    fun `no transcripts db - start, request, notice, worker and delete create none`() = runBlocking {
        assertFalse(TranscriptDatabase.exists(context))

        LibraryTextDeleter.atAppStart(context)
        assertEquals(DeleteStamps.RequestSeq(0L, unread = false), DeleteStamps.requestSeqNow(context))
        assertEquals(0, TextSidecarRefresh.staleCount(context).first())
        assertEquals(TextSidecarRefresh.Pass(0, 0), TextSidecarRefresh.runOnce(context))
        val result = LibraryTextDeleter.deleteNow(context, listOf("a.ogg"), LibraryRowActions.Page.Transcripts, seq = 1L)

        assertFalse("an A2 entry point created transcripts.db", TranscriptDatabase.exists(context))
        assertTrue(enqueued.isEmpty())
        assertEquals(listOf("a.ogg"), result.deleted)
        assertEquals(0, result.sidecarsPending)
    }
}
