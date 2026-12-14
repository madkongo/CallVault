/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N2-001 (BabApps #335/#431): what the user marks on a MERGED call (star, tags, note, a transcript made of the merged
 * file, marks, a summary) is carried to the parts when the merge is taken apart. Before this the star, tags, note and
 * transcript of the merged call were deleted with it, and a starred merge became N unstarred calls the next clean-up
 * could delete.
 */
class UnMergeCarriesUserDataTest : MergeHarness() {
    private suspend fun splitLegacy(j: String): MergeService.Outcome {
        listOf(partA,partB).forEach { dao.deleteByName(it); java.io.File(context.filesDir,it).delete() }
        return MergeService.unMerge(context,j)
    }


    private suspend fun mergedWithMarks(): String {
        val merged = merge(partA, partB)
        // The user works on the merged call.
        tdb.favouriteDao().add(merged)
        tdb.tagDao().add(RecordingTagEntry(merged, "lawyer"))
        tdb.tagDao().add(RecordingTagEntry(merged, "flat"))
        note(merged, "my note on the merged call")
        return merged
    }

    @Test
    fun `un-merge puts the merged call's star and tags on every part`() = runBlocking {
        val merged = mergedWithMarks()

        val outcome = splitLegacy(merged)

        assertEquals(MergeService.Outcome.UnMerged(2), outcome)
        listOf(partA, partB).forEach { part ->
            assertTrue("$part starred", tdb.favouriteDao().isFavourite(part))
            assertEquals(listOf("flat", "lawyer"), tdb.tagDao().tagsFor(part))
        }
    }

    @Test
    fun `un-merge keeps the merged call's note, on the first part, beside the part's own note`() = runBlocking {
        note(partA, "part A's own note")
        val merged = mergedWithMarks()

        splitLegacy(merged)

        val first = tdb.noteDao().note(partA)!!.text
        assertTrue(first, "part A's own note" in first)
        assertTrue(first, "my note on the merged call" in first)
        assertTrue("under the localized heading", first.contains(context.getString(com.baba.callvault.R.string.merge_note_heading)))
        assertFalse("not on the second part", "my note on the merged call" in (tdb.noteDao().note(partB)?.text ?: ""))
    }

    @Test
    fun `un-merge splits a transcript made of the merged file by the manifest, for parts that have none`() = runBlocking {
        val merged = merge(partA, partB)
        // Transcribed as one file: one line in each half, at the merged call's own times (B starts at 1000 ms).
        tdb.transcriptDao().upsertTranscript(
            com.baba.callvault.data.transcripts.db.TranscriptEntry(merged, TranscriptState.DONE, "model", "en", 1L, null)
        )
        tdb.transcriptDao().replaceSegments(
            merged,
            listOf(
                com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry(0, merged, 100, 800, "first half words", null),
                com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry(0, merged, 1_200, 1_900, "second half words", null),
            )
        )

        splitLegacy(merged)

        val a = tdb.transcriptDao().segmentsFor(partA)
        val b = tdb.transcriptDao().segmentsFor(partB)
        assertEquals(listOf("first half words"), a.map { it.text })
        assertEquals(listOf("second half words"), b.map { it.text })
        // Shifted to the part's own time: B began at 1000 ms on the merged timeline.
        assertEquals(200L, b.single().startMs)
        assertNotNull(tdb.transcriptDao().findTranscript(partB))
    }

    @Test
    fun `un-merge leaves a part's own transcript alone when it has one`() = runBlocking {
        transcribe(partA, "A's own words")
        val merged = merge(partA, partB)
        tdb.transcriptDao().replaceSegments(
            merged,
            listOf(com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry(0, merged, 100, 800, "re-transcribed words", null))
        )

        splitLegacy(merged)

        assertEquals(listOf("A's own words"), tdb.transcriptDao().segmentsFor(partA).map { it.text })
    }

    @Test
    fun `the merged call's rows remain after the parts hold them`() = runBlocking {
        val merged = mergedWithMarks()

        splitLegacy(merged)

        assertTrue(tdb.favouriteDao().isFavourite(merged))
        assertNotNull(tdb.noteDao().note(merged))
        assertTrue(tdb.tagDao().tagsFor(merged).isNotEmpty())
        assertTrue(RecordingDatabase.get(context).mergePartDao().partsOf(merged).isNotEmpty())
        assertTrue(tdb.favouriteDao().isFavourite(partA))
    }
}
