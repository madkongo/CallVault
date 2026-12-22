/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import com.baba.callvault.data.recordings.AppCallNames
import com.baba.callvault.data.transcripts.TranscriptRekey
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #560 D10, D13 (T11, T16): an app call's mark follows its file. A merge's output takes its first input's mark; each
 * unmerge output takes its own part's mark, also when its name had to be bumped; a rename the app re-links copies it. The real
 * merge and unmerge run over the harness's catalog; nothing removes the old mark (D5a).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppCallMarkFollowsTest : MergeHarness() {

    private val template = "{date}_{source}_{contact_name}"

    @Before
    fun marks() {
        context.getSharedPreferences("cv_app_call_names", Context.MODE_PRIVATE).edit().clear().commit()
        AppCallNames.resetForTest(context)
        AppCallNames.record(partA, "WhatsApp", template)
        AppCallNames.record(partB, "Signal", template)
    }

    @After
    fun forget() = AppCallNames.resetForTest(null)

    @Test
    fun `T11 T16b the merge takes its first input's mark, and each unmerge output its own part's, bumped or not`() = runBlocking {
        val outcome = MergeService.merge(context, partA, listOf(partB))
        assertTrue("$outcome", outcome is MergeService.Outcome.Merged)
        val merged = (outcome as MergeService.Outcome.Merged).mergedName
        assertEquals("WhatsApp", AppCallNames.markOf(merged)?.label)
        val before = published.size
        assertEquals(MergeService.Outcome.UnMerged(2), MergeService.unMerge(context, merged))
        val parts = published.drop(before).map { it.name }
        assertEquals(2, parts.size)
        assertTrue("a part name was bumped: $parts", parts.any { it != partA && it != partB })
        assertEquals(listOf("WhatsApp", "Signal"), parts.map { AppCallNames.markOf(it)?.label })
        // Kept on disk: a restart still reads them.
        AppCallNames.resetForTest(context)
        assertEquals("Signal", AppCallNames.markOf(parts[1])?.label)
    }

    @Test
    fun `T16a a rename the app re-links copies the mark and keeps the old one`() = runBlocking {
        val renamed = "renamed by a file manager.m4a"
        TranscriptRekey.rename(context, partA, renamed)
        assertEquals("WhatsApp", AppCallNames.markOf(renamed)?.label)
        assertEquals("WhatsApp", AppCallNames.markOf(partA)?.label)
    }

    @Test
    fun `L3 a rename refused because the new name already has data copies no mark`() = runBlocking {
        val taken = "renamed by a file manager.m4a"
        transcribe(taken, "its own words")
        assertFalse(TranscriptRekey.rename(context, partA, taken))
        assertNull(AppCallNames.markOf(taken))
    }

    @Test
    fun `L3 a merge whose publish fails copies no mark to the name it tried`() = runBlocking {
        val tried = mutableListOf<String>()
        afterPublish = { tried += it.name; throw java.io.IOException("the folder went away") }
        val outcome = runCatching { MergeService.merge(context, partA, listOf(partB)) }.getOrNull()
        assertFalse("$outcome", outcome is MergeService.Outcome.Merged)
        assertTrue("the publish was tried", tried.isNotEmpty())
        tried.forEach { assertNull(it, AppCallNames.markOf(it)) }
    }
}
