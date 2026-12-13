/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.utils.safelog.SafeLine
import io.mockk.every
import io.mockk.mockkObject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * BabApps #582 D6, the merge journal end to end through [MergeService.merge]: a merge that cannot reach CATALOGUED undoes itself and
 * leaves both originals exactly as they were, and a folder that cannot be listed for a free name does not stop a merge (N6).
 */
class MergeJournalTest : MergeHarness() {

    private val lines = CopyOnWriteArrayList<String>()
    private val defaultSync = RunJournal.syncFolder
    private val journals get() = File(context.filesDir, RunJournal.FOLDER)

    @Before
    fun setUpLines() {
        TestHolds.reset()
        mockkObject(CallEndLog)
        every { CallEndLog.record(any(), any()) } answers { lines += secondArg<SafeLine>().render() }
    }

    @After
    fun resetJournals() {
        RunJournal.syncFolder = defaultSync
        journals.deleteRecursively()
        TestHolds.reset()
    }

    private suspend fun originalsUntouched() {
        assertEquals(setOf(partA, partB, partC), dao.getAll().map { it.displayName }.toSet())
        assertTrue(File(context.filesDir, partA).exists() && File(context.filesDir, partB).exists())
        assertTrue("no journal is left", journals.listFiles().orEmpty().none { it.name.endsWith(RunJournal.SUFFIX) })
    }

    @Test
    fun `T27 T45 a CATALOGUED write that fails undoes the merge and keeps both originals with their notes`() = runBlocking {
        note(partA, "keep me")
        RunJournal.syncFolder = { dir ->
            if (dir.listFiles().orEmpty().any { it.name.endsWith(RunJournal.SUFFIX) && it.readText().contains("#step\tCATALOGUED") }) throw IOException("sync")
        }

        val outcome = MergeService.merge(context, partA, listOf(partB))

        assertEquals("$outcome", MergeFailure.STORAGE, (outcome as MergeService.Outcome.Failed).failure)
        originalsUntouched()
        assertEquals("keep me", tdb.noteDao().note(partA)?.text)
        assertTrue("$lines", lines.any { it.contains("rolled back") || it.contains("undone") })
    }

    @Test
    fun `T48 a publish that fails keeps both originals and leaves nothing held`() = runBlocking {
        every { SafHelper.publishStagedRecording(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns null

        val outcome = MergeService.merge(context, partA, listOf(partB))

        assertEquals("$outcome", MergeFailure.SAVE_FAILED, (outcome as MergeService.Outcome.Failed).failure)
        originalsUntouched()
        assertEquals(MergeGuard.Verdict.FREE, MergeGuard.verdict(context, partA))
    }

    @Test
    fun `T53 a folder that cannot be listed for a free name does not stop the merge`() = runBlocking {
        every { SafHelper.listFolder(any(), any(), any()) } throws IllegalStateException("provider gone")

        val outcome = MergeService.merge(context, partA, listOf(partB))

        assertTrue("$outcome", outcome is MergeService.Outcome.Merged)
        assertTrue("$lines", lines.any { it.contains("could not be listed for a free name") })
        assertNotNull(dao.findByName((outcome as MergeService.Outcome.Merged).mergedName))
        assertTrue("the journal ends with the run", journals.listFiles().orEmpty().none { it.name.endsWith(RunJournal.SUFFIX) })
    }
}
