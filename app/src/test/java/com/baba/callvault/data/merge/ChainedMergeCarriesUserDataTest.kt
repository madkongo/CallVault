/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N2-002 (BabApps #335/#431): merging a merged call carried only the ORIGINAL parts' rows. Its own star, tags, note and
 * transcript were cascaded away when it was retired, so a starred, annotated merge became an unstarred, note-less one.
 */
class ChainedMergeCarriesUserDataTest : MergeHarness() {

    @org.junit.Before
    fun everyMergeVerifiesTwentyFrames() {
        // Two merges run back to back and neither is taken apart, so every verification reads the merged file's 20 frames.
        io.mockk.every { MergeFormat.frameCount(any()) } returns 20
    }

    @Test
    fun `merging a starred merged call keeps its star, tags and note on the new merge`() = runBlocking {
        val m1 = merge(partA, partB)
        tdb.favouriteDao().add(m1)
        tdb.tagDao().add(RecordingTagEntry(m1, "lawyer"))
        note(m1, "note written on M1")

        val m2 = merge(m1, partC)

        assertTrue("M2 starred", tdb.favouriteDao().isFavourite(m2))
        assertTrue("lawyer" in tdb.tagDao().tagsFor(m2))
        assertTrue(tdb.noteDao().note(m2)?.text.orEmpty().contains("note written on M1"))
    }

    @Test
    fun `the merged input's own transcript is shifted by where it landed when its parts have none`() = runBlocking {
        val m1 = merge(partA, partB)
        // M1 was transcribed as a file of its own; A and B never were.
        transcribe(m1, "words on the first merge")

        // M1 is the SECOND input here, so it lands 1000 ms in.
        val m2 = merge(partC, m1)

        val segments = tdb.transcriptDao().segmentsFor(m2)
        assertEquals(listOf("words on the first merge"), segments.map { it.text })
        assertEquals(1_000L, segments.single().startMs)
    }

    @Test
    fun `an input that was not a merge is unaffected`() = runBlocking {
        tdb.favouriteDao().add(partC)
        val m2 = merge(partA, partC)

        assertTrue("a star on a plain input still carries", tdb.favouriteDao().isFavourite(m2))
        assertFalse(tdb.favouriteDao().isFavourite(partA))
    }
}
