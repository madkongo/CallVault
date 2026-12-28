/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.net.Uri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.merge.MergeService.Outcome
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.ui.common.RunStop
import com.baba.callvault.ui.common.UnMergeResume
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class UnMergeParkedStateTest : MergeHarness() {

    private val kind = RunJournal.Kind.MERGE
    private fun history(key: String, step: RunJournal.Step = RunJournal.Step.PUBLISHED) {
        RunJournal.write(context.filesDir, RunJournal.Journal(kind, key, step, listOf(
            RunJournal.Named(RunJournal.Role.INPUT, partA), RunJournal.Named(RunJournal.Role.OUTPUT,key)), retire=true))
    }

    @Test fun historyNeverReplays() = runBlocking<Unit> {
        val j = merge(partA,partB)
        history(j,RunJournal.Step.CATALOGUED)
        history(partC)
        assertEquals(MergeGuard.Verdict.FREE,MergeGuard.verdict(context,partA))
        UnMergeResume.run(context)
        assertTrue(RunJournal.all(context.filesDir).isEmpty())
        assertTrue(listOf(j,partA,partB,partC).all { dao.findByName(it)!=null })
        assertEquals(0,deletes)
        assertEquals(1,published.size)
    }

    @Test fun sharedHistoryWithLiveOwner() = runBlocking<Unit> {
        val list = MergeGuard.listFolder
        try {
            for (reverse in listOf(false,true)) {
                history(partB)
                history(partC,RunJournal.Step.CATALOGUED)
                MergeGuard.listFolder = { dir -> list(dir)?.sortedBy { it.name }?.let {
                    (if (reverse) it.reversed() else it).toTypedArray()
                } }
                val live = CallBusy.claim(listOf(partB),RunJournal.fileNameOf(kind,partB))!!
                try {
                    UnMergeResume.run(context)
                    assertEquals(partB,RunJournal.all(context.filesDir).single().second.key)
                    assertEquals(MergeGuard.Verdict.FREE,MergeGuard.verdict(context,partA,MergeGuard.Act.TRASH))
                    assertEquals(MergeGuard.Verdict.HELD,MergeGuard.verdict(context,partB))
                    assertEquals(0,deletes)
                } finally { CallBusy.release(live) }
                assertEquals(RunStop.Told.STOPPED,RunStop.stop(context,kind,partB))
            }
        } finally { MergeGuard.listFolder = list }
    }

    @Test fun stopOutcomes() = runBlocking<Unit> {
        history(partB)
        val live = CallBusy.claim(listOf(partB),RunJournal.fileNameOf(kind,partB))!!
        assertEquals(RunStop.Told.BUSY,RunStop.stop(context,kind,partB))
        CallBusy.release(live)
        val read = MergeGuard.readFile
        try {
            MergeGuard.readFile = { throw java.io.IOException() }
            assertEquals(RunStop.Told.FAILED,RunStop.stop(context,kind,partB))
            assertTrue(RunJournal.fileOf(context.filesDir,kind,partB).exists())
        } finally { MergeGuard.readFile = read }
        assertEquals(RunStop.Told.STOPPED,RunStop.stop(context,kind,partB))
        assertEquals(RunStop.Told.GONE,RunStop.stop(context,kind,partB))
    }

    @Test fun refusedRemoval() = runBlocking<Unit> {
        history(partC)
        val old = RunStop.remove
        try {
            RunStop.remove = { false }
            assertEquals(RunStop.Told.FAILED,RunStop.stop(context,kind,partC))
            assertTrue(RunJournal.fileOf(context.filesDir,kind,partC).exists())
            assertEquals(MergeGuard.Verdict.FREE,MergeGuard.verdict(context,partC))
        } finally { RunStop.remove = old }
        assertEquals(RunStop.Told.STOPPED,RunStop.stop(context,kind,partC))
    }

    @Test fun lockTimeout() = kotlinx.coroutines.test.runTest {
        history(partC)
        com.baba.callvault.data.recordings.RecordingDeleter.withDeleteLock {
            assertEquals(RunStop.Told.FAILED,RunStop.stop(context,kind,partC))
        }
        assertTrue(RunJournal.fileOf(context.filesDir,kind,partC).exists())
    }

}
