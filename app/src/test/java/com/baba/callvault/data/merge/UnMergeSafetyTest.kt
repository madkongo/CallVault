/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.net.Uri
import com.baba.callvault.data.transcripts.db.*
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

class UnMergeSafetyTest : MergeHarness() {

    @Test fun secondPublishFails() = runBlocking<Unit> {
        val j = merge(partA, partB)
        beforePublish = { if (published.size == 2) error("offline") }
        assertEquals(Outcome.Failed(MergeFailure.SAVE_FAILED), MergeService.unMerge(context, j))
        assertEquals(2, published.size)
        assertNotNull(dao.findByName(published.last().name))
        assertTrue(published.all { it.exists() })
        assertEquals(0, deletes)
        assertEquals(2, manifests.partsOf(j).size)
        assertTrue(published.first().delete())
        UnMergeResume.run(context)
        com.baba.callvault.system.storage.StaleTempSweep.run(context.filesDir,File(context.cacheDir,"merge-temp"),System.currentTimeMillis()+86400000)
        assertArrayEquals(ByteArray(50) { 7 }, published.last().readBytes())
        val scratch = MergeScratch.list(context).single()
        val dest = File(output, "part-copy")
        assertTrue(MergeScratch.export(context, scratch, Uri.fromFile(dest)))
        assertArrayEquals(ByteArray(50) { 7 }, dest.readBytes())
    }

    @Test fun equalCountHiddenName() = runBlocking<Unit> {
        note(partA, "legacy")
        val j = merge(partA, partB)
        dao.deleteByName(partA)
        val other = File(context.filesDir, partA)
        assertFalse(AdoptionGuard.mayAddFound(context, partA, Uri.fromFile(other)))
        assertEquals(Outcome.UnMerged(2), MergeService.unMerge(context, j))
        assertNull(dao.findByName(partA))
        assertArrayEquals(ByteArray(50), other.readBytes())
        assertArrayEquals(ByteArray(50) { 7 }, published[1].readBytes())
        assertEquals("legacy", tdb.noteDao().note(partA)?.text)
    }

    @Test fun legacyAndRemote() = runBlocking<Unit> {
        val j = merge(partA, partB)
        val parts = manifests.partsOf(j).map { it.copy(originalOrigin = null) }
        manifests.deleteParts(j)
        manifests.insertAll(parts)
        dao.deleteByName(partA)
        File(context.filesDir, partA).delete()
        dao.upsert(dao.findByName(partB)!!.copy(localUri = null, driveUri = "content://drive/b"))
        File(context.filesDir, partB).delete()
        repeat(2) { assertEquals(Outcome.UnMerged(2), MergeService.unMerge(context, j)) }
        assertEquals(RecordingOrigin.LEGACY, dao.findByName(partA)?.origin)
        assertEquals("content://drive/b", dao.findByName(partB)?.driveUri)
        assertEquals(5, published.map { it.name }.distinct().size)
        assertEquals(parts, manifests.partsOf(j))
    }

    @Test fun trashedOriginal() = runBlocking<Unit> {
        val j = merge(partA,partB)
        dao.deleteByName(partA)
        File(context.filesDir,partA).delete()
        note(partA,"retained")
        tdb.trashDao().put(TrashEntry(partA,TrashKind.RECORDING,TrashState.IN_TRASH,true,1L,30,
            LocalPlacement.NONE,null,null,null,null,null,"content://drive/a",50L,1L,"[]",null,null,null,null,50L,1L))
        assertEquals(Outcome.UnMerged(2),MergeService.unMerge(context,j))
        assertNull(dao.findByName(partA))
        assertEquals("retained",tdb.noteDao().note(partA)?.text)
        assertNotEquals(partA,published[1].name)
    }

    @Test fun invalidPartitions() = runBlocking<Unit> {
        val j = merge(partA, partB)
        val (a,b) = manifests.partsOf(j)
        val bad = listOf(listOf(a), listOf(b), listOf(a,b.copy(position=3)), listOf(a,b.copy(frameStart=9)),
            listOf(a,b.copy(frameStart=11)), listOf(a,b.copy(frameCount=Int.MAX_VALUE)), listOf(a,b.copy(frameCount=9)))
        for (rows in bad) {
            manifests.deleteParts(j)
            manifests.insertAll(rows)
            assertEquals(Outcome.Refused(MergeFailure.INCOMPLETE), MergeService.unMerge(context,j))
            assertEquals(Outcome.Refused(MergeFailure.INCOMPLETE), MergeService.merge(context,j,listOf(partC)))
            assertEquals(1, published.size)
        }
    }

    @Test fun appendedTail() = runBlocking<Unit> {
        val j = merge(partA,partB)
        published.single().appendBytes(ByteArray(5))
        assertEquals(Outcome.Refused(MergeFailure.INCOMPLETE),MergeService.unMerge(context,j))
        assertEquals(Outcome.Refused(MergeFailure.INCOMPLETE),MergeService.merge(context,j,listOf(partC)))
        assertEquals(1,published.size)
    }

    @Test fun badConcatBoundary() = runBlocking<Unit> {
        every { AudioConcat.concat(any(),any(),any()) } answers {
            java.io.FileOutputStream(secondArg<FileDescriptor>()).write(ByteArray(100))
            listOf(AudioConcat.PartBoundary(0,9,0,900000,0,0),AudioConcat.PartBoundary(9,11,900000,1100000,0,0))
        }
        assertEquals(Outcome.Refused(MergeFailure.INCOMPLETE),MergeService.merge(context,partA,listOf(partB)))
        assertTrue(published.isEmpty())
    }

    @Test fun shortCutSurvives() = runBlocking<Unit> {
        val j = merge(partA,partB)
        val short = byteArrayOf(1,2,3)
        every { AudioSplit.split(any(),any(),any(),any()) } answers {
            java.io.FileOutputStream(thirdArg<List<FileDescriptor>>().first()).write(short)
            throw java.io.IOException()
        }
        assertTrue(MergeService.unMerge(context,j) is Outcome.Failed)
        published.single().delete()
        UnMergeResume.run(context)
        com.baba.callvault.system.storage.StaleTempSweep.run(context.filesDir,File(context.cacheDir,"merge-temp"),System.currentTimeMillis()+86400000)
        val item = MergeScratch.list(context).single { it.local?.length() == 3L }
        val dest = File(output,"short")
        assertTrue(MergeScratch.export(context,item,Uri.fromFile(dest)))
        assertArrayEquals(short,dest.readBytes())
    }

    @Test fun unknownEnd() = runBlocking<Unit> {
        val j = merge(partA, partB)
        every { MergeFormat.frameCount(any()) } returns -1
        assertEquals(Outcome.Refused(MergeFailure.INCOMPLETE), MergeService.unMerge(context,j))
        assertEquals(Outcome.Refused(MergeFailure.INCOMPLETE), MergeService.merge(context,j,listOf(partC)))
        assertEquals(1, published.size)
    }

}
