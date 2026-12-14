/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.net.Uri
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.updates.UpdateCallGate
import com.baba.callvault.utils.safelog.SafeLine
import io.mockk.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FilterInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MergeDownloadCleanupTest : MergeHarness() {
    private val remote get() = File(context.filesDir,partB)
    private var prior = emptySet<File>()
    private fun scratch() = File(context.filesDir,"unmerge").walkTopDown()
        .single { it.name.startsWith("download-") && it.isFile && it !in prior }

    private suspend fun prepareRemote(): RecordingEntry {
        prior = File(context.filesDir,"unmerge").walkTopDown().toSet()
        val row = requireNotNull(dao.findByName(partB))
        return row.copy(localUri=null,localSizeBytes=null,driveUri=row.localUri,driveSizeBytes=50)
            .also { dao.upsert(it) }
    }

    private suspend fun saved(): MergeOffer {
        val result = MergeService.merge(context,partA,listOf(partB))
        assertTrue(result.toString(), result is MergeService.Outcome.Merged)
        assertNotNull(dao.findByName(published.single().name))
        assertFalse(CallBusy.isBusy(partB))
        assertEquals(0,deletes)
        return requireNotNull((result as MergeService.Outcome.Merged).result)
    }

    private fun changed(change: (RecordingEntry) -> RecordingEntry) = runBlocking<Unit> {
        val row = prepareRemote()
        afterPublish = { runBlocking { dao.upsert(change(row)) } }
        saved()
        assertArrayEquals(remote.readBytes(),scratch().readBytes())
    }

    @Test fun changedUri() = changed { it.copy(driveUri=Uri.fromFile(File(context.filesDir,partC)).toString()) }
    @Test fun changedSize() = changed { it.copy(driveSizeBytes=51) }
    @Test fun changedTime() = changed { it.copy(lastModified=it.lastModified+1) }

    @Test fun identicalReplacements() = runBlocking<Unit> {
        prepareRemote()
        afterPublish = {
            val replacement = ByteArray(50) { 5 }
            remote.writeBytes(replacement)
            scratch().writeBytes(replacement)
        }
        saved()
        assertArrayEquals(ByteArray(50) { 5 },scratch().readBytes())
    }

    private suspend fun atClose(action: () -> Unit, attempt: suspend () -> Unit) {
        prepareRemote()
        val read = MergeIO.stream
        val entered = AtomicBoolean()
        try {
            MergeIO.stream = { c,u ->
                val input = read(c,u)
                if (u != Uri.fromFile(remote) || published.isEmpty()) input
                else object : FilterInputStream(requireNotNull(input)) {
                    override fun close() {
                        super.close()
                        entered.set(true)
                        action()
                    }
                }
            }
            attempt()
            assertTrue(entered.get())
        } finally { MergeIO.stream = read }
    }

    @Test fun callAtClose() = runBlocking<Unit> {
        val busy = AtomicBoolean()
        every { UpdateCallGate.callFree(any(),any()) } answers { !busy.get() }
        atClose({ busy.set(true) }) {
            val result = saved()
            busy.set(false)
            assertArrayEquals(remote.readBytes(),scratch().readBytes())
            assertEquals(MergeIssue.SELECTION,result.display(context))
        }
    }

    @Test fun cleanupException() = runBlocking<Unit> {
        val unavailable = AtomicBoolean()
        every { UpdateCallGate.callFree(any(),any()) } answers {
            if (unavailable.getAndSet(false)) throw SecurityException()
            true
        }
        atClose({ unavailable.set(true) }) {
            val result = saved()
            assertArrayEquals(remote.readBytes(),scratch().readBytes())
            assertEquals(MergeIssue.SELECTION,result.display(context))
        }
    }

    @Test fun cancellationIsRethrown() = runBlocking<Unit> {
        val cancel = AtomicBoolean()
        every { UpdateCallGate.callFree(any(),any()) } answers {
            if (cancel.getAndSet(false)) throw CancellationException("cleanup cancelled")
            true
        }
        atClose({ cancel.set(true) }) {
            try {
                MergeService.merge(context,partA,listOf(partB))
                fail("lost cancellation")
            } catch (expected: CancellationException) {
                assertArrayEquals(remote.readBytes(),scratch().readBytes())
            }
        }
    }

    @Test fun cancelledAtClose() = runBlocking<Unit> {
        val task = launch(start=CoroutineStart.LAZY) {
            val caller = coroutineContext.job
            atClose({ caller.cancel() }) { MergeService.merge(context,partA,listOf(partB)) }
        }
        withTimeout(15000) { task.join() }
        assertTrue(task.isCancelled)
        assertFalse(CallBusy.isBusy(partB))
        assertArrayEquals(remote.readBytes(),scratch().readBytes())
    }

    @Test fun lateProof() = runBlocking<Unit> {
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        afterPublish = { MergeIO.limitForTest = 1000L }
        atClose({
            try { check(release.await(10,TimeUnit.SECONDS)) } finally { closed.countDown() }
        }) {
            try { saved() } finally { release.countDown() }
            assertTrue(closed.await(5,TimeUnit.SECONDS))
            assertArrayEquals(remote.readBytes(),scratch().readBytes())
        }
    }

    @Test fun failedUnlink() = runBlocking<Unit> {
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        mockkObject(CallEndLog)
        every { CallEndLog.record(any(),any()) } answers { lines.add(secondArg<SafeLine>().render()); Unit }
        // Force File.delete() to return false even on a privileged test host.
        atClose({
            val file = scratch()
            val moved = File(file.parentFile,"held")
            check(file.renameTo(moved) && file.mkdir() && moved.renameTo(File(file,"copy")))
        }) {
            val result = saved()
            assertTrue(lines.toString(),lines.any { it.contains("step 7 threw") })
            assertEquals(MergeIssue.SELECTION,result.display(context))
        }
    }
}
