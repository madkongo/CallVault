/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.CallSummaryEntry
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The carrier's one promise (BabApps #431): it MOVES a star, it never drops one - and it changes nothing when it cannot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserDataCarrierTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val db get() = TranscriptDatabase.get(context)
    private val m = "merged-carry.ogg"
    private val a = "part-a-carry.ogg"
    private val b = "part-b-carry.ogg"

    @After
    fun tearDown(): Unit = runBlocking {
        listOf(m, a, b).forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE) }
    }

    @Test
    fun `with no target nothing is carried and the star stays where it is`() = runBlocking {
        db.favouriteDao().add(m)

        val ok = UserDataCarrier.carry(context, listOf(CarrySide(m)), emptyList(), CarryPlan.UNMERGE)

        assertFalse(ok)
        assertTrue("the star was not deleted without a target to hold it", db.favouriteDao().isFavourite(m))
    }

    @Test
    fun `an un-merge star lands on every target before it leaves the source`() = runBlocking {
        db.favouriteDao().add(m)
        db.tagDao().add(RecordingTagEntry(m, "work"))
        db.noteDao().upsertNote(RecordingNoteEntry(m, "one note", 1L))

        val ok = UserDataCarrier.carry(context, listOf(CarrySide(m)), listOf(CarrySide(a, 0, 1_000), CarrySide(b, 1_000, 1_000)), CarryPlan.UNMERGE, "From the merged call")

        assertTrue(ok)
        listOf(a, b).forEach { assertTrue(db.favouriteDao().isFavourite(it)); assertEquals(listOf("work"), db.tagDao().tagsFor(it)) }
        assertTrue(db.favouriteDao().isFavourite(m))
        assertEquals("one note", db.noteDao().note(m)?.text)
        assertEquals(listOf("work"), db.tagDao().tagsFor(m))
        assertEquals("From the merged call\none note", db.noteDao().note(a)?.text)
    }

    @Test
    fun `a merge copies the star, the tag union and the notes, once each, and leaves the sources alone`() = runBlocking {
        db.favouriteDao().add(a)
        db.tagDao().add(RecordingTagEntry(a, "x")); db.tagDao().add(RecordingTagEntry(b, "x")); db.tagDao().add(RecordingTagEntry(b, "y"))
        db.noteDao().upsertNote(RecordingNoteEntry(a, "same\n\nfirst", 1L)); db.noteDao().upsertNote(RecordingNoteEntry(b, "same\n\nsecond", 1L))

        UserDataCarrier.carry(context, listOf(CarrySide(a, 0, 1_000), CarrySide(b, 1_000, 1_000)), listOf(CarrySide(m)), CarryPlan.MERGE)

        assertTrue(db.favouriteDao().isFavourite(m))
        assertEquals(listOf("x", "y"), db.tagDao().tagsFor(m))
        assertEquals("a paragraph both notes share is written once", "same\n\nfirst\n\nsecond", db.noteDao().note(m)?.text)
        assertTrue("the source keeps its own star", db.favouriteDao().isFavourite(a))
    }

    @Test
    fun `the ledger is dirty for every target, so the sidecars are rewritten`() = runBlocking {
        db.favouriteDao().add(m)

        UserDataCarrier.carry(context, listOf(CarrySide(m)), listOf(CarrySide(a, 0, 1_000), CarrySide(b, 1_000, 1_000)), CarryPlan.UNMERGE)

        assertTrue(db.userSyncDao().find(a)!!.isDirty)
        assertTrue(db.userSyncDao().find(b)!!.isDirty)
        listOf(a, b).forEach { db.userSyncDao().deleteFor(it) }
    }

    @Test
    fun `T56 an un-merge carried twice gives the first part the merged summary once and never puts it in its note`() = runBlocking {
        db.summaryDao().upsert(CallSummaryEntry(m, "{\"s\":1}", "model", createdAt = 1L, searchText = "the merged summary"))
        val parts = listOf(CarrySide(a, 0, 1_000), CarrySide(b, 1_000, 1_000))

        repeat(2) { UserDataCarrier.carry(context, listOf(CarrySide(m)), parts, CarryPlan.UNMERGE, "From the merged call") } // a re-run after a death

        assertEquals("{\"s\":1}", db.summaryDao().summary(a)?.document)
        assertFalse("${db.noteDao().note(a)?.text}", db.noteDao().note(a)?.text.orEmpty().contains("the merged summary"))
    }
}
