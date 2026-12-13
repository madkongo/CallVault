/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.merge

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.userdata.UserDataCarrier
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.utils.safelog.SafeLine
import io.mockk.coEvery
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Un-merge outlives its screen and never shares a working folder (BabApps #582, review F3 and F4).
 *
 * Every test runs [MergeService.unMerge] over a real in-memory catalog with the audio layer and the folder stubbed, and
 * checks what is left in the catalog, the folder calls and the working folders afterwards.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnMergeCancelSafeTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private val merged = "20260901_143200.001+0300_out_5551234.m4a"
    private val partA = "20260901_143200.000+0300_out_5551234.m4a"
    private val partB = "20260901_144000.000+0300_in_5551234.m4a"
    private val merged2 = "20260902_090000.001+0300_out_5559999.m4a"
    private val partC = "20260902_090000.000+0300_out_5559999.m4a"
    private val partD = "20260902_091000.000+0300_in_5559999.m4a"
    private val folder = "content://com.android.externalstorage.documents/tree/primary%3ARec"
    private val cutBytes = 40
    private val lines = CopyOnWriteArrayList<String>()

    private fun uriOf(name: String) = Uri.parse("$folder/document/primary%3ARec%2F$name")
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val parts get() = RecordingDatabase.get(context).mergePartDao()
    private val workRoot get() = File(context.filesDir, "unmerge")

    @Before
    fun setUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        AppPreferences(context).setRecordingFolderUri(Uri.parse(folder))
        addMerged(merged, partA, partB, 1L)
        addMerged(merged2, partC, partD, 5L)

        mockkObject(SafHelper, AudioSplit, MergeFormat, StorageRouter, CallEndLog)
        every { AudioSplit.split(any(), any(), any(), any()) } answers {
            thirdArg<List<FileDescriptor>>().forEach { FileOutputStream(it).write(ByteArray(cutBytes)) }
        }
        every { MergeFormat.frameCount(any()) } returns 10
        every { SafHelper.deleteDocument(any(), any()) } returns true
        every { SafHelper.fileSize(any(), any()) } returns cutBytes.toLong()
        every { SafHelper.publishStagedRecording(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers { uriOf(thirdArg()) }
        justRun { StorageRouter.route(any(), any(), any(), any()) }
        every { CallEndLog.record(any(), any()) } answers { lines += secondArg<SafeLine>().render() }
    }

    private suspend fun addMerged(name: String, first: String, second: String, base: Long) {
        val file = File(context.filesDir, name).apply { writeBytes(ByteArray(80)) }
        RecordingCatalog.recordLocal(context, name, Uri.fromFile(file), 80L, 1_000L, origin = RecordingOrigin.RECORDED)
        parts.insertAll(
            listOf(
                MergePartEntry(name, 1, first, 0, 10, 0L, 1_000_000L, base, 0L, 0L),
                MergePartEntry(name, 2, second, 10, 10, 1_000_000L, 1_000_000L, base + 1, 0L, 0L),
            )
        )
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        TestHolds.reset()
        listOf(merged, merged2).forEach { parts.deleteParts(it) }
        listOf(merged, merged2, partA, partB, partC, partD).forEach { dao.deleteByName(it) }
    }

    // ---- F3: the screen going away ----

    @Test
    fun `a cancel right after the first part is published still ends with every part catalogued and the merged call gone`() = runBlocking {
        val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) { MergeService.unMerge(context, merged) }
        every { SafHelper.publishStagedRecording(any(), any(), partA, any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            job.cancel()
            uriOf(partA)
        }

        job.start()
        job.join()

        assertNull("the merged call is retired once its parts are in", dao.findByName(merged))
        assertEquals(uriOf(partA).toString(), dao.findByName(partA)?.localUri)
        assertEquals(uriOf(partB).toString(), dao.findByName(partB)?.localUri)
        assertTrue(parts.partsOf(merged).isEmpty())
        assertFalse("no working folder is left behind", workRoot.exists() && workRoot.list().orEmpty().isNotEmpty())
    }

    @Test
    fun `a cancel while the parts are being cut changes nothing the user owns and leaves no working folder`() = runBlocking {
        val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) { MergeService.unMerge(context, merged) }
        every { AudioSplit.split(any(), any(), any(), any()) } answers {
            thirdArg<List<FileDescriptor>>().forEach { FileOutputStream(it).write(ByteArray(cutBytes)) }
            job.cancel()
        }

        job.start()
        job.join()
        assertTrue("the stop before publishing is written down: $lines", lines.any { it.contains("cancelled while the parts were being cut") })

        verify(exactly = 0) { SafHelper.publishStagedRecording(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        assertNotNull("the merged call is untouched", dao.findByName(merged)?.localUri)
        assertEquals(2, parts.partsOf(merged).size)
        assertNull(dao.findByName(partA))
        assertFalse(workRoot.exists() && workRoot.list().orEmpty().isNotEmpty())
    }

    // ---- F4: one working folder per run, one run per merged call ----

    @Test
    fun `two un-merges of different calls at once both succeed with their own working folders`() = runBlocking {
        val bothCutting = CountDownLatch(2)
        val sources = CopyOnWriteArrayList<File>()
        every { AudioSplit.split(any(), any(), any(), any()) } answers {
            thirdArg<List<FileDescriptor>>().forEach { FileOutputStream(it).write(ByteArray(cutBytes)) }
            bothCutting.countDown()
            assertTrue("the second run never started its cut", bothCutting.await(10, TimeUnit.SECONDS))
        }
        every { SafHelper.publishStagedRecording(any(), any(), any(), any(), capture(sources), any(), any(), any(), any(), any(), any()) } answers { uriOf(thirdArg()) }

        val first = async(Dispatchers.IO) { MergeService.unMerge(context, merged) }
        val second = async(Dispatchers.IO) { MergeService.unMerge(context, merged2) }

        assertEquals(MergeService.Outcome.UnMerged(2), first.await())
        assertEquals(MergeService.Outcome.UnMerged(2), second.await())
        assertEquals("each run staged in its own folder", 2, sources.map { it.parentFile?.name }.toSet().size)
        assertTrue(dao.findByName(partA) != null && dao.findByName(partC) != null)
    }

    @Test
    fun `a second un-merge of the same call while one runs is refused as busy and the first still finishes`() = runBlocking {
        val cutting = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { AudioSplit.split(any(), any(), any(), any()) } answers {
            thirdArg<List<FileDescriptor>>().forEach { FileOutputStream(it).write(ByteArray(cutBytes)) }
            cutting.countDown()
            release.await(10, TimeUnit.SECONDS)
        }

        val first = async(Dispatchers.IO) { MergeService.unMerge(context, merged) }
        assertTrue(cutting.await(10, TimeUnit.SECONDS))
        val second = MergeService.unMerge(context, merged)
        release.countDown()

        assertEquals(MergeService.Outcome.Refused(MergeFailure.UNMERGE_RUNNING), second)
        assertEquals(MergeService.Outcome.UnMerged(2), first.await())
        assertTrue("the refusal is written to the always-on log: $lines", lines.any { it.contains("already in progress") })
    }

    @Test
    fun nextRunPreservesDeadCut() = runBlocking {
        File(workRoot, "9999-dead-run").apply { mkdirs() }.resolve(partA).writeBytes(ByteArray(7))

        val outcome = MergeService.unMerge(context, merged)

        assertEquals(MergeService.Outcome.UnMerged(2), outcome)
        val previous = File(workRoot, "9999-dead-run").resolve(partA)
        assertTrue(previous.isFile && previous.readBytes().contentEquals(ByteArray(7)))
    }

    // ---- an interrupted run can be run again ----

    /** Publishes by copying the cut part into the app's files, so a re-run can read the published document back and compare its bytes. */
    private fun publishByCopying() {
        every { SafHelper.publishStagedRecording(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val out = File(context.filesDir, "pub-" + thirdArg<String>())
            arg<File>(4).copyTo(out, overwrite = true)
            Uri.fromFile(out)
        }
    }

    private fun publishedFile(name: String) = File(context.filesDir, "pub-$name")

    private fun dieWhilePublishingB() {
        publishByCopying()
        every { SafHelper.publishStagedRecording(any(), any(), partB, any(), any(), any(), any(), any(), any(), any(), any()) } throws OutOfMemoryError("the process died here")
        try {
            runBlocking { MergeService.unMerge(context, merged) }
        } catch (_: OutOfMemoryError) {
        }
    }

    @Test
    fun `running again after a run that died mid-publish reuses the published part and makes no second copy`() = runBlocking {
        dieWhilePublishingB()
        assertNotNull("the merged call is still there after the death", dao.findByName(merged))
        publishByCopying()

        val outcome = MergeService.unMerge(context, merged)

        assertEquals(MergeService.Outcome.UnMerged(2), outcome)
        verify(exactly = 1) { SafHelper.publishStagedRecording(any(), any(), partA, any(), any(), any(), any(), any(), any(), any(), any()) }
        assertEquals(Uri.fromFile(publishedFile(partA)).toString(), dao.findByName(partA)?.localUri)
        assertEquals(Uri.fromFile(publishedFile(partB)).toString(), dao.findByName(partB)?.localUri)
        assertNull(dao.findByName(merged))
        assertTrue(parts.partsOf(merged).isEmpty())
    }

    @Test
    fun `a published part with the right size but other bytes is published again and the rejection is logged`() = runBlocking {
        dieWhilePublishingB()
        publishedFile(partA).writeBytes(ByteArray(cutBytes) { 1 }) // same size, not the cut
        publishByCopying()

        val outcome = MergeService.unMerge(context, merged)

        assertEquals(MergeService.Outcome.UnMerged(2), outcome)
        verify(exactly = 2) { SafHelper.publishStagedRecording(any(), any(), partA, any(), any(), any(), any(), any(), any(), any(), any()) }
        assertTrue("$lines", lines.any { it.contains("was removed by its URI and is published again") }) // D8: a URI line's partial document is ours (PARTIAL_PART_REMOVED)
    }

    @Test
    fun `a published part that cannot be read back is published again`() = runBlocking {
        dieWhilePublishingB()
        assertTrue(publishedFile(partA).delete())
        publishByCopying()

        assertEquals(MergeService.Outcome.UnMerged(2), MergeService.unMerge(context, merged))
        verify(exactly = 2) { SafHelper.publishStagedRecording(any(), any(), partA, any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a throw while retiring the merged call is told as unfinished and the next app start finishes it`() = runBlocking {
        publishByCopying()
        mockkObject(MergeMetadata)
        coEvery { MergeMetadata.onUnMerge(any(), any()) } throws IllegalStateException("boom")

        val first = MergeService.unMerge(context, merged)

        assertEquals(MergeFailure.UNMERGE_UNFINISHED, (first as MergeService.Outcome.Failed).failure)
        assertNull("the merged call's file and row went first", dao.findByName(merged))
        assertNotNull(dao.findByName(partA))
        assertNotNull(dao.findByName(partB))
        assertEquals("the record stays: it is what says this un-merge is unfinished", listOf(merged), UnMergeRun.pendingNames(context.filesDir))
        assertTrue("$lines", lines.any { it.startsWith("un-merge: step 5 threw") })
        coEvery { MergeMetadata.onUnMerge(any(), any()) } returns Unit

        com.baba.callvault.ui.common.UnMergeResume.run(context)

        io.mockk.coVerify(exactly = 2) { MergeMetadata.onUnMerge(any(), merged) }
        assertTrue("the leftovers are cleared and the record is gone", UnMergeRun.pendingNames(context.filesDir).isEmpty())
        verify(exactly = 1) { SafHelper.publishStagedRecording(any(), any(), partA, any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a re-run after the merged call's row went but its manifest stayed finishes the retirement`() = runBlocking {
        publishByCopying()
        io.mockk.mockkObject(com.baba.callvault.data.recordings.RecordingCatalog)
        // the death between the row and the manifest: the row goes, the cascade that would drop the manifest does not run
        coEvery { com.baba.callvault.data.recordings.RecordingCatalog.removeName(any(), merged, any()) } coAnswers {
            dao.deleteByName(merged)
            throw IllegalStateException("died here")
        }

        val first = MergeService.unMerge(context, merged)

        assertEquals(MergeFailure.UNMERGE_UNFINISHED, (first as MergeService.Outcome.Failed).failure)
        assertNull(dao.findByName(merged))
        assertEquals(2, parts.partsOf(merged).size)
        io.mockk.unmockkObject(com.baba.callvault.data.recordings.RecordingCatalog)

        val second = MergeService.unMerge(context, merged)

        assertEquals(MergeService.Outcome.UnMerged(2), second)
        assertTrue(parts.partsOf(merged).isEmpty())
        assertTrue(UnMergeRun.pendingNames(context.filesDir).isEmpty())
        verify(exactly = 1) { SafHelper.publishStagedRecording(any(), any(), partA, any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    // ---- merge and un-merge never share a call ----

    @Test
    fun `a merge that includes a call being un-merged is refused, and an un-merge of a call a merge holds is refused`() = runBlocking {
        val cutting = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { AudioSplit.split(any(), any(), any(), any()) } answers {
            thirdArg<List<FileDescriptor>>().forEach { FileOutputStream(it).write(ByteArray(cutBytes)) }
            cutting.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        val running = async(Dispatchers.IO) { MergeService.unMerge(context, merged) }
        assertTrue(cutting.await(10, TimeUnit.SECONDS))

        val merge = MergeService.merge(context, merged2, listOf(merged))
        assertTrue("the list stops offering the call: ${MergeGuard.protectedNames.value}", merged in MergeGuard.protectedNames.value)
        release.countDown()

        assertEquals(MergeService.Outcome.Refused(MergeFailure.UNMERGE_RUNNING), merge)
        assertEquals(MergeService.Outcome.UnMerged(2), running.await())
        assertFalse(merged in MergeGuard.protectedNames.value)

        val claim = TestHolds.hold(context, listOf(merged2, partC), RunJournal.Kind.MERGE, key = merged2)
        try {
            assertEquals(MergeService.Outcome.Refused(MergeFailure.UNMERGE_RUNNING), MergeService.unMerge(context, merged2))
        } finally {
            TestHolds.release(context, claim)
        }
    }

    // ---- an app start finishes what a dead process left ----

    @Test
    fun `at app start an un-merge a dead process left is finished and the person is told`() = runBlocking {
        dieWhilePublishingB()
        publishByCopying()
        assertEquals(listOf(merged), UnMergeRun.pendingNames(context.filesDir))

        com.baba.callvault.ui.common.UnMergeResume.run(context)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        assertNull(dao.findByName(merged))
        assertNotNull(dao.findByName(partB))
        assertTrue(UnMergeRun.pendingNames(context.filesDir).isEmpty())
        assertEquals(context.getString(com.baba.callvault.R.string.unmerge_progress_done), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        assertTrue("$lines", lines.any { it.contains("finishing an un-merge") })
    }

    @Test
    fun `at app start a record of an un-merge whose merged call is gone is cleared quietly, not run again`() = runBlocking {
        dieWhilePublishingB()
        parts.deleteParts(merged)
        dao.deleteByName(merged)

        com.baba.callvault.ui.common.UnMergeResume.run(context)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        assertTrue(UnMergeRun.pendingNames(context.filesDir).isEmpty())
        assertTrue("$lines", lines.any { it.contains("dropped the record") })
        assertNull("nothing for the person to decide, so no toast", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        verify(exactly = 1) { SafHelper.publishStagedRecording(any(), any(), partA, any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    // ---- failures are told, never thrown, and logged always-on ----

    @Test
    fun `a failure while carrying the merged call's data keeps the call, is not thrown, and is logged`() = runBlocking {
        mockkObject(UserDataCarrier)
        coEvery { UserDataCarrier.carry(any(), any(), any(), any(), any()) } throws IllegalStateException("db closed")

        val outcome = MergeService.unMerge(context, merged)

        assertTrue("$outcome", outcome is MergeService.Outcome.Failed)
        assertEquals(MergeFailure.CATALOGUE_FAILED_PARTIAL, (outcome as MergeService.Outcome.Failed).failure)
        assertNotNull("the merged call is kept", dao.findByName(merged))
        assertEquals(2, parts.partsOf(merged).size)
        assertTrue("an always-on line says why: $lines", lines.any { it.startsWith("un-merge") })
        assertFalse("no name or message in an always-on line: $lines", lines.any { it.contains(partA) || it.contains("db closed") })
    }

    @Test
    fun `a part that cannot be restored writes an always-on line without any call name`() = runBlocking {
        every { SafHelper.publishStagedRecording(any(), any(), partB, any(), any(), any(), any(), any(), any(), any(), any()) } returns null

        val outcome = MergeService.unMerge(context, merged)

        assertTrue(outcome is MergeService.Outcome.Failed)
        assertTrue("$lines", lines.any { it.startsWith("un-merge") && it.contains("restoring part 2 of 2 failed") })
        assertFalse(lines.any { it.contains(partB) || it.contains(merged) })
    }

    // ---- the user is told, even with no screen ----

    @Test
    fun `when the screen is gone the user is still told how it ended, in the dialog's own words`() {
        com.baba.callvault.ui.common.UnMergeUnseen.tell(context, MergeFailure.RESTORE_FAILED_PARTIAL)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(context.getString(com.baba.callvault.R.string.merge_failed_unmerge_partial), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        assertTrue("$lines", lines.any { it.contains("screen was closed") && it.contains("ok=false") })

        com.baba.callvault.ui.common.UnMergeUnseen.tell(context, null)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(context.getString(com.baba.callvault.R.string.unmerge_progress_done), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `a throw while taking back a restored part is told, not thrown`() = runBlocking {
        every { SafHelper.publishStagedRecording(any(), any(), partB, any(), any(), any(), any(), any(), any(), any(), any()) } returns null
        every { SafHelper.deleteDocument(any(), partA) } throws SecurityException("revoked")

        val outcome = MergeService.unMerge(context, merged)

        assertEquals(MergeFailure.RESTORE_FAILED_PARTIAL, (outcome as MergeService.Outcome.Failed).failure)
        assertNotNull(dao.findByName(merged))
        assertTrue("$lines", lines.any { it.contains("taking back a restored part threw") })
        assertFalse(CallBusy.isBusy(merged))
    }

    @Test
    fun `a throw before anything is cut is told, nothing is changed and the call is free again`() = runBlocking {
        mockkObject(RecordingDatabase)
        every { RecordingDatabase.get(any()) } throws IllegalStateException("database closed")
        val outcome = try {
            MergeService.unMerge(context, merged)
        } finally {
            io.mockk.unmockkObject(RecordingDatabase)
        }

        assertEquals(MergeFailure.UNMERGE_FAILED, (outcome as MergeService.Outcome.Failed).failure)
        assertTrue("$lines", lines.any { it.startsWith("un-merge: step 1 threw") })
        assertFalse(CallBusy.isBusy(merged))
        assertFalse(workRoot.exists() && workRoot.list().orEmpty().isNotEmpty())
        assertNotNull(dao.findByName(merged))
    }

    @Test
    fun `an early refusal writes an always-on line with no call name`() = runBlocking {
        val outcome = MergeService.unMerge(context, partA)

        assertEquals(MergeService.Outcome.Refused(MergeFailure.NOT_A_MERGE), outcome)
        assertTrue("$lines", lines.any { it == "un-merge: refused, NOT_A_MERGE" })
        assertFalse(lines.any { it.contains(partA) })
    }

    // ---- guards ----

    @Test
    fun `the source wraps the publish-and-retire call, and only it, in NonCancellable, after the cut`() {
        val src = File(listOf(File("."), File("app")).first { File(it, "src/main/java/com/baba/callvault").isDirectory },
            "src/main/java/com/baba/callvault/data/merge/MergeService.kt").readText()
        val body = functionBody(src, "unMergeUnderRun")
        val cancellable = Regex("""withContext\(NonCancellable\)\s*\{\s*publishAndRetire\(""").find(body)
        assertNotNull("un-merge must run publishAndRetire inside withContext(NonCancellable), as merge does", cancellable)
        assertTrue("the cut must stay stoppable: split before the non-cancellable block", body.indexOf("AudioSplit.split") in 0 until cancellable!!.range.first)
        assertEquals("NonCancellable only where the service needs it", 2, Regex("NonCancellable").findAll(body).count())
        assertFalse("a fixed, shared working folder that every run wipes at its start",
            Regex("""File\(context\.filesDir,\s*"unmerge"\)\.apply\s*\{\s*deleteRecursively""").containsMatchIn(src))
    }

    @Test
    fun `the structure check is not satisfied by a comment, and trips on the old shape`() {
        val onlyComment = "private suspend fun unMergeUnderRun() {\n // withContext(NonCancellable) { publishAndRetire( }\n AudioSplit.split()\n}"
        assertNull(Regex("""withContext\(NonCancellable\)\s*\{\s*publishAndRetire\(""").find(functionBody(onlyComment, "unMergeUnderRun")))
        assertTrue(Regex("""File\(context\.filesDir,\s*"unmerge"\)\.apply\s*\{\s*deleteRecursively""").containsMatchIn("""val staging = File(context.filesDir, "unmerge").apply { deleteRecursively(); mkdirs() }"""))
    }

    /** The body of [name] with comments removed, so a word in a comment can never satisfy a structural check. */
    private fun functionBody(src: String, name: String): String {
        val code = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\\n]*"), "")
        val start = code.indexOf("fun $name(")
        var depth = 0
        var i = code.indexOf('{', code.indexOf(')', start))
        val from = i
        while (i < code.length) {
            if (code[i] == '{') depth++
            if (code[i] == '}' && --depth == 0) break
            i++
        }
        return code.substring(from, i + 1)
    }
}
