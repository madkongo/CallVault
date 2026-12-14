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

class UnMergeResumeLimitTest : MergeHarness() {

    @Test fun unreadableHistoryIsInert() = runBlocking<Unit> {
        val file = File(RunJournal.folder(context.filesDir).apply { mkdirs() }, "old.tsv").apply { writeText("broken") }
        val old = MergeGuard.readFile
        var reads = 0
        try {
            MergeGuard.readFile = { reads++; it.readText() }
            UnMergeResume.run(context)
            repeat(10) { assertEquals(MergeGuard.Verdict.FREE, MergeGuard.verdict(context,partA)) }
            assertEquals(1,reads)
            assertTrue(file.exists())
            assertTrue(MergeGuard.unreadable.value)
        } finally { MergeGuard.readFile = old }
    }

    @Test fun activeCallStopsBeforeNextPart() = runBlocking<Unit> {
        val j = merge(partA,partB)
        afterPublish = { every { com.baba.callvault.system.updates.UpdateCallGate.callFree(any(), any()) } returns false }
        assertEquals(Outcome.Refused(MergeFailure.CALL_ACTIVE), MergeService.unMerge(context,j))
        assertEquals(2,published.size)
        assertNotNull(dao.findByName(j))
        assertTrue(MergeGuard.protectedNames.value.isEmpty())
    }

}
