/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.net.Uri
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.UntrackedRecordings
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #157: automatic deletion needs PROOF that CallVault wrote the file (its catalogue origin), never a name pattern.
 * A custom template with no {date} (`{contact_name}_{day-}_{time-}`) makes the name grammar match other apps' audio.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RetentionAuthorshipTest {

    /** A template with no unique CallVault stamp: its grammar also matches `audio_2024-03-05_14-22-10`. */
    private val dateLess = "audio_{day-}_{time-}"
    private val foreignShape = "audio_2024-03-05_14-22-10.ogg"
    private val builtInName = "20240101_101010.000+0200_in_0501111111.ogg"

    private fun row(name: String, origin: RecordingOrigin) = RecordingEntry(name, localUri = "content://x/$name", origin = origin)

    private fun ours(name: String, origin: RecordingOrigin, merged: Set<String> = emptySet()) =
        RetentionPolicy.isOursToSweep(row(name, origin), merged)

    @Test
    fun `a row CallVault wrote is swept whatever its name`() {
        listOf(RecordingOrigin.RECORDED, RecordingOrigin.MERGED, RecordingOrigin.RESCUED, RecordingOrigin.WAITING, RecordingOrigin.REPAIRED)
            .forEach { assertTrue(it.name, ours("anything at all.ogg", it)) }
    }

    @Test
    fun `every origin has a decided sweepability, and a new one must be added here`() {
        val expected = mapOf(
            RecordingOrigin.RECORDED to true, RecordingOrigin.MERGED to true, RecordingOrigin.RESCUED to true,
            RecordingOrigin.WAITING to true, RecordingOrigin.REPAIRED to true, RecordingOrigin.CONFIRMED to true,
            RecordingOrigin.FOUND to false, RecordingOrigin.DRIVE_SEEN to false, RecordingOrigin.UNKNOWN to false,
            RecordingOrigin.IMPORTED to false, RecordingOrigin.LEGACY to false, // LEGACY with a name that is not built in
        )
        assertEquals("a name for every origin", RecordingOrigin.entries.toSet(), expected.keys)
        RecordingOrigin.entries.forEach { assertEquals(it.name, expected.getValue(it), ours(foreignShape, it)) }
    }

    @Test
    fun `LEGACY is ambiguous, so it is swept only by the built-in stamp or as a merge output`() {
        assertFalse(ours("Recording_20240305_142210.m4a", RecordingOrigin.LEGACY)) // an honor-preset name
        assertTrue(ours(builtInName, RecordingOrigin.LEGACY))
        assertTrue(ours("Merged call.m4a", RecordingOrigin.LEGACY, merged = setOf("Merged call.m4a")))
    }

    @Test
    fun `the user's confirmation makes a file sweepable, an own writer still replaces it, a scan never touches it`() {
        assertTrue(ours(foreignShape, RecordingOrigin.CONFIRMED))
        assertFalse(RecordingOrigin.CONFIRMED.isOwnWriter)
        val kept = RecordingOrigin.merge(RecordingOrigin.CONFIRMED, "content://x/a", RecordingOrigin.FOUND, null)
        assertEquals(RecordingOrigin.CONFIRMED to RecordingOrigin.MergeOutcome.KEPT, kept)
        assertEquals(RecordingOrigin.CONFIRMED to RecordingOrigin.MergeOutcome.KEPT, RecordingOrigin.merge(RecordingOrigin.CONFIRMED, null, RecordingOrigin.DRIVE_SEEN, null))
        assertEquals(RecordingOrigin.CONFIRMED to RecordingOrigin.MergeOutcome.KEPT, RecordingOrigin.merge(RecordingOrigin.CONFIRMED, null, RecordingOrigin.UNKNOWN, null))
        assertEquals(RecordingOrigin.RECORDED, RecordingOrigin.merge(RecordingOrigin.CONFIRMED, "content://x/a", RecordingOrigin.RECORDED, "content://x/a").first)
    }

    @Test
    fun `a found or seen row is never swept even when its name fits the custom template`() {
        listOf(RecordingOrigin.FOUND, RecordingOrigin.DRIVE_SEEN, RecordingOrigin.UNKNOWN, RecordingOrigin.IMPORTED).forEach {
            assertFalse("$it with a custom-template name", ours(foreignShape, it))
            assertFalse("$it with a built-in name", ours(builtInName, it))
        }
    }

    @Test
    fun `a merge output is proven by the merge record`() {
        assertTrue(ours("Merged call.m4a", RecordingOrigin.FOUND, merged = setOf("Merged call.m4a")))
    }

    @Test
    fun `a row from before the origin column needs the built-in CallVault stamp, never the active template`() {
        assertFalse(ours(foreignShape, RecordingOrigin.LEGACY))
        assertTrue(ours(builtInName, RecordingOrigin.LEGACY))
    }

    @Test
    fun `the name test alone never proves authorship`() {
        // The grammar says yes to this name under the date-less template; the row's origin says nobody proved it.
        assertTrue(com.baba.callvault.data.recordings.AuthoredName.isCallVaultName(foreignShape, dateLess))
        assertFalse(RetentionPolicy.isOursToSweep(row(foreignShape, RecordingOrigin.FOUND), emptySet()))
    }

    private fun item(name: String) = RecordingItem(
        uri = Uri.parse("content://x/$name"), displayName = name, sizeBytes = 10L, lastModified = 1L,
        direction = null, displayDate = null, startedAtMillis = 1L, number = null,
    )

    @Test
    fun `a file with no catalogue row is never offered for deletion, and is counted`() {
        val listed = listOf(item(foreignShape), item(builtInName), item("unrelated.mp3"))

        val split = UntrackedRecordings.splitByProof(listed, known = emptySet())

        assertEquals(emptyList<RecordingItem>(), split.deletable)
        assertEquals(listed, split.leftAlone)
    }

    @Test
    fun `a file the catalogue already knows is not counted as untracked`() {
        val split = UntrackedRecordings.splitByProof(listOf(item(builtInName)), known = setOf(builtInName))

        assertEquals(emptyList<RecordingItem>(), split.leftAlone)
        assertEquals(emptyList<RecordingItem>(), split.deletable)
    }
}
