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

class UnMergeCancelSafeTest : MergeHarness() {

    @Test fun cancelledAfterFirst() = runBlocking<Unit> {
        val j = merge(partA,partB)
        try {
            MergeService.unMerge(context,j) { _, finished -> if (finished) throw kotlinx.coroutines.CancellationException() }
            fail("cancellation lost")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertTrue(MergeGuard.protectedNames.value.isEmpty())
            assertEquals(2,published.size)
            assertNotNull(dao.findByName(published.last().name))
            assertNotNull(dao.findByName(j))
        }
    }

    @Test fun stalledRead() = stall("read")
    @Test fun stalledClose() = stall("close")
    @Test fun stalledDrive() = stall("drive")
    @Test fun stalledLength() = stall("length")

    private fun stall(at: String) = runBlocking<Unit> {
        val j = merge(partA,partB)
        val resume = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val worker = java.util.concurrent.atomic.AtomicReference<Thread>()
        val oldClose = MergeIO.close
        val oldQuery = MergeIO.query
        val oldStream = MergeIO.stream
        fun block() {
            worker.set(Thread.currentThread())
            try {
                try { resume.await(2,TimeUnit.SECONDS) } catch (_: InterruptedException) { resume.await(2,TimeUnit.SECONDS) }
            } finally { finished.countDown() }
        }
        when(at) {
            "read" -> every { MergeFormat.frameCount(any()) } answers { block(); frames(firstArg()) }
            "close" -> MergeIO.close = { oldClose(it); block() }
            "length" -> MergeIO.query = { c, uri -> block(); oldQuery(c,uri) }
            "drive" -> {
                val row = dao.findByName(partC)!!
                dao.upsert(row.copy(localUri=null,driveUri=row.localUri,driveSizeBytes=50))
                MergeIO.stream = { _, _ -> object: java.io.ByteArrayInputStream(ByteArray(50)) {
                    override fun read(b:ByteArray, off:Int, len:Int):Int {
                        if (available() < 50) block()
                        return super.read(b,off,minOf(25,len))
                    }
                } }
            }
        }
        MergeIO.limitForTest = 200L
        try {
            val result = if (at=="drive") MergeService.merge(context,partA,listOf(partC)) else MergeService.unMerge(context,j)
            assertTrue("$result",result is Outcome.Failed)
            assertTrue(MergeGuard.protectedNames.value.isEmpty())
            assertEquals(if (at=="length") 2 else 1,published.size)
            assertEquals(1L,finished.count)
            if(at!="length") assertEquals(Outcome.Refused(MergeFailure.BUSY),MergeService.unMerge(context,j))
        } finally {
            resume.countDown()
            MergeIO.limitForTest = null
            MergeIO.close = oldClose
            MergeIO.query = oldQuery
            MergeIO.stream = oldStream
        }
        assertTrue(finished.await(3,TimeUnit.SECONDS))
        if (at != "length") {
            worker.get().join(3000)
            assertFalse(worker.get().isAlive)
        }
        assertEquals(Outcome.UnMerged(2),MergeService.unMerge(context,j))
    }

}
