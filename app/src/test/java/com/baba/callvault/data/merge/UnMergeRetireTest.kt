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

class UnMergeRetireTest : MergeHarness() {

    @Test fun preserveJoin() = runBlocking<Unit> {
        val j = merge(partA, partB)
        beforePublish = { runBlocking { dao.setDrive(j, "content://drive/j", 100) } }
        mockkObject(com.baba.callvault.data.recordings.RecordingCatalog)
        assertEquals(Outcome.UnMerged(2), MergeService.unMerge(context,j))
        assertEquals("content://drive/j", dao.findByName(j)?.driveUri)
        assertEquals(0, deletes)
        coVerify(exactly=0) { com.baba.callvault.data.recordings.RecordingCatalog.removeName(any(),any(),any()) }
        assertEquals(2, manifests.partsOf(j).size)
        assertTrue(MergeGuard.protectedNames.value.isEmpty())
    }

    @Test fun startupPreservesShortCutJoinAndDownloadAfterSourceLoss() = runBlocking<Unit> {
        io.mockk.unmockkObject(SafHelper)
        val cut = File(File(context.filesDir,"unmerge"), "dead-run").apply { mkdirs() }.resolve(partA)
        val stage = File(context.filesDir, "merge_stage_dead.tmp")
        val download = File(context.cacheDir, "merge-temp").apply { mkdirs() }.resolve("old-download")
        val interrupted = listOf(cut, stage, download)
        val audio = byteArrayOf(7, 4, 2)
        interrupted.forEach { it.writeBytes(audio); it.setLastModified(1L) }
        assertTrue(File(context.filesDir, partA).delete())
        com.baba.callvault.ui.common.UnMergeResume.sweepLeftovers(context)
        com.baba.callvault.system.storage.StaleTempSweep.run(context.filesDir, download.parentFile, System.currentTimeMillis())
        interrupted.forEach { assertTrue(it.name, it.isFile && audio.contentEquals(it.readBytes())) }
    }


}
