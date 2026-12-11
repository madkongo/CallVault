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
import com.baba.callvault.data.transcripts.db.TextKind
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G11-A2 §8 `RekeyCarriesMarksTest`: "a rename moves the dirty row and the stamp (kind and `id` kept); a target that already has
 * a dirty row or a same-kind stamp → the rename succeeds and the higher `id` is kept (R3-M2)." Through [TranscriptRekey.rename],
 * the production entry point (DeviceFolderRescan, the G02-E repair).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RekeyCarriesMarksTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db get() = TranscriptDatabase.get(context)
    private val marks get() = db.textDeleteDao()

    @Before
    fun setUp() = runBlocking<Unit> {
        db.transcriptDao().allTranscripts().forEach { db.transcriptDao().deleteFor(it.displayName) }
        TextDeleteTestKit.reset(context)
    }

    @After
    fun tearDown() = runBlocking<Unit> {
        db.transcriptDao().allTranscripts().forEach { db.transcriptDao().deleteFor(it.displayName) }
        TextDeleteTestKit.reset(context)
    }

    @Test
    fun `a rename moves the dirty mark and every stamp, kind and id kept`() = runBlocking {
        val t = marks.stamp("old.ogg", TextKind.TRANSCRIPT, 1L)
        val s = marks.stamp("old.ogg", TextKind.SUMMARY, 1L)
        marks.markDirty("old.ogg", 100L)
        val since = marks.dirty("old.ogg")!!.since

        assertTrue(TranscriptRekey.rename(context, "old.ogg", "new.ogg"))

        assertEquals(t, marks.newestId("new.ogg", TextKind.TRANSCRIPT))
        assertEquals(s, marks.newestId("new.ogg", TextKind.SUMMARY))
        assertEquals(since, marks.dirty("new.ogg")!!.since)
        assertTrue(marks.stampsFor("old.ogg").isEmpty())
        assertNull(marks.dirty("old.ogg"))
    }

    @Test
    fun `a target that already has a dirty mark and same-kind stamps - the rename succeeds and the higher id wins`() = runBlocking {
        val oldT = marks.stamp("old.ogg", TextKind.TRANSCRIPT, 1L)  // lower than the target's
        val newT = marks.stamp("new.ogg", TextKind.TRANSCRIPT, 1L)
        val newS = marks.stamp("new.ogg", TextKind.SUMMARY, 1L)
        val oldS = marks.stamp("old.ogg", TextKind.SUMMARY, 1L)      // higher than the target's
        marks.markDirty("new.ogg", 500L)
        marks.markDirty("old.ogg", 100L)
        marks.countFailedRun("old.ogg", marks.dirty("old.ogg")!!.since)
        marks.countFailedRun("old.ogg", marks.dirty("old.ogg")!!.since)

        assertTrue("a clash on the new tables must never fail a rename", TranscriptRekey.rename(context, "old.ogg", "new.ogg"))

        assertTrue(oldT < newT && newS < oldS)
        assertEquals(newT, marks.newestId("new.ogg", TextKind.TRANSCRIPT))
        assertEquals(oldS, marks.newestId("new.ogg", TextKind.SUMMARY))
        val merged = marks.dirty("new.ogg")!!
        val targetSince = 500L
        assertTrue("a worker that read either mark must not clear the merged one (${merged.since})", merged.since > targetSince && merged.since > 100L)
        assertEquals(0, marks.clearDirtyIf("new.ogg", targetSince))
        assertEquals("the larger attempt count", 2, merged.attempts)
        assertTrue(marks.stampsFor("old.ogg").isEmpty())
        assertNull(marks.dirty("old.ogg"))
    }

    @Test
    fun `a refused rename (the target holds data of its own) moves no mark either`() = runBlocking {
        db.transcriptDao().upsertTranscript(TranscriptEntry("new.ogg", TranscriptState.DONE, updatedAt = 1L))
        val t = marks.stamp("old.ogg", TextKind.TRANSCRIPT, 1L)
        marks.markDirty("old.ogg", 100L)

        assertEquals(false, TranscriptRekey.rename(context, "old.ogg", "new.ogg"))

        assertEquals(t, marks.newestId("old.ogg", TextKind.TRANSCRIPT))
        assertNull(marks.newestId("new.ogg", TextKind.TRANSCRIPT))
        assertEquals(100L, marks.dirty("old.ogg")!!.since)
    }
}
