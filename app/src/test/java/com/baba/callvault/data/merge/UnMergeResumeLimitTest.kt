/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.merge

import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.settings.DistributionFreeze
import com.baba.callvault.data.userdata.UserDataCarrier
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.system.updates.UpdateCallGate
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.ui.common.UnMergeResume
import com.baba.callvault.utils.safelog.SafeLine
import io.mockk.coEvery
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The app-start resume of an un-merge never repeats a failure that does not clear (BabApps #582, review round 3): three attempts in
 * all, counted before the attempt; no attempt at all while its precondition is missing; no attempt during a call; one notice at the end.
 * Every test runs the real [UnMergeResume] and [MergeService.unMerge] over an in-memory catalog; only the audio layer and the folder are stubbed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnMergeResumeLimitTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private val merged = "20260901_143200.001+0300_out_5551234.m4a"
    private val partA = "20260901_143200.000+0300_out_5551234.m4a"
    private val partB = "20260901_144000.000+0300_in_5551234.m4a"
    private val folder = "content://com.android.externalstorage.documents/tree/primary%3ARec"
    private val cutBytes = 40
    private val lines = CopyOnWriteArrayList<String>()
    private val splits = AtomicInteger()

    private fun uriOf(name: String) = Uri.parse("$folder/document/primary%3ARec%2F$name")
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val parts get() = RecordingDatabase.get(context).mergePartDao()
    private val notices get() = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications

    @Before
    fun setUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        AppPreferences(context).setRecordingFolderUri(Uri.parse(folder))
        val file = File(context.filesDir, merged).apply { writeBytes(ByteArray(80)) }
        RecordingCatalog.recordLocal(context, merged, Uri.fromFile(file), 80L, 1_000L, origin = RecordingOrigin.RECORDED)
        parts.insertAll(
            listOf(
                MergePartEntry(merged, 1, partA, 0, 10, 0L, 1_000_000L, 1L, 0L, 0L),
                MergePartEntry(merged, 2, partB, 10, 10, 1_000_000L, 1_000_000L, 2L, 0L, 0L),
            )
        )
        UnMergeResume.callPollMs = 1L
        UnMergeResume.callMaxPolls = 3
        mockkObject(SafHelper, AudioSplit, MergeFormat, StorageRouter, CallEndLog)
        every { AudioSplit.split(any(), any(), any(), any()) } answers {
            splits.incrementAndGet()
            thirdArg<List<FileDescriptor>>().forEach { FileOutputStream(it).write(ByteArray(cutBytes)) }
        }
        every { MergeFormat.frameCount(any()) } returns 10
        every { SafHelper.deleteDocument(any(), any()) } returns true
        every { SafHelper.fileSize(any(), any()) } returns cutBytes.toLong()
        every { SafHelper.publishStagedRecording(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val out = File(context.filesDir, "pub-" + thirdArg<String>())
            arg<File>(4).copyTo(out, overwrite = true)
            Uri.fromFile(out)
        }
        justRun { StorageRouter.route(any(), any(), any(), any()) }
        every { CallEndLog.record(any(), any()) } answers { lines += secondArg<SafeLine>().render() }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        UpdateCallGate.resetForTest()
        UnMergeResume.callPollMs = 30_000L
        UnMergeResume.callMaxPolls = 120
        unmockkAll()
        parts.deleteParts(merged)
        listOf(merged, partA, partB).forEach { dao.deleteByName(it) }
    }

    /** A first run that dies while publishing part B: a journal, part A published, nothing catalogued. */
    private fun dieWhilePublishingB() {
        every { SafHelper.publishStagedRecording(any(), any(), partB, any(), any(), any(), any(), any(), any(), any(), any()) } throws OutOfMemoryError("the process died here")
        try {
            runBlocking { MergeService.unMerge(context, merged) }
        } catch (_: OutOfMemoryError) {
        }
        splits.set(0)
        every { SafHelper.publishStagedRecording(any(), any(), partB, any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val out = File(context.filesDir, "pub-" + thirdArg<String>())
            arg<File>(4).copyTo(out, overwrite = true)
            Uri.fromFile(out)
        }
    }

    private fun carryAlwaysFails() {
        mockkObject(UserDataCarrier)
        coEvery { UserDataCarrier.carry(any(), any(), any(), any(), any()) } returns false
    }

    private fun resume() = runBlocking { UnMergeResume.run(context) }

    // ---- fix 1: a failure that does not clear stops after three attempts ----

    @Test
    fun `a resume that keeps failing is attempted three times in all, then parked with one notice and nothing deleted`() = runBlocking {
        dieWhilePublishingB()
        carryAlwaysFails()

        repeat(6) { resume() }

        io.mockk.coVerify(exactly = 3) { UserDataCarrier.carry(any(), any(), any(), any(), any()) } // one pass per attempt, three attempts
        assertEquals(3, UnMergeRun.attemptsOf(context.filesDir, merged))
        assertEquals("the journal is parked, not deleted", listOf(merged), UnMergeRun.pendingNames(context.filesDir))
        assertNotNull("the original is kept", dao.findByName(merged))
        assertNotNull("the restored calls are kept", dao.findByName(partA))
        assertNotNull(dao.findByName(partB))
        assertEquals("one persistent notice, however many starts", 1, notices.size)
        assertEquals(0, ShadowToast.shownToastCount())
        assertTrue("an always-on line says it gave up: $lines", lines.any { it.contains("giving up") })
    }

    @Test
    fun `the notice names the recording and says the restored calls and the original are kept, not that nothing was changed`() = runBlocking {
        dieWhilePublishingB()
        carryAlwaysFails()

        repeat(4) { resume() }

        val text = notices.single().extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
        assertEquals(context.getString(R.string.unmerge_resume_stuck, merged), text)
        assertFalse(text.contains("nothing was changed", ignoreCase = true))
        assertFalse("no failure toast with the old words", ShadowToast.shownToastCount() > 0)
    }

    @Test
    fun `an error thrown out of an attempt still counts, so a crashing un-merge can crash the app at most three times`() = runBlocking {
        dieWhilePublishingB()
        every { SafHelper.publishStagedRecording(any(), any(), partB, any(), any(), any(), any(), any(), any(), any(), any()) } throws OutOfMemoryError("deterministic")

        var crashes = 0
        repeat(6) {
            try {
                resume()
            } catch (_: OutOfMemoryError) {
                crashes++
            }
        }

        assertEquals(3, crashes)
        assertEquals(3, UnMergeRun.attemptsOf(context.filesDir, merged))
        assertEquals(listOf(merged), UnMergeRun.pendingNames(context.filesDir))
        assertEquals(1, notices.size)
    }

    @Test
    fun `no attempt is made while the recordings folder is not set, one notice is shown, and it resumes when the folder is back`() = runBlocking {
        dieWhilePublishingB()
        AppPreferences(context).setRecordingFolderUri(null)

        repeat(3) { resume() }

        assertEquals(0, splits.get())
        assertEquals(0, UnMergeRun.attemptsOf(context.filesDir, merged))
        assertEquals(listOf(merged), UnMergeRun.pendingNames(context.filesDir))
        assertEquals(1, notices.size)

        AppPreferences(context).setRecordingFolderUri(Uri.parse(folder))
        resume()

        assertNull("the folder is back, so the un-merge finished", dao.findByName(merged))
        assertTrue(UnMergeRun.pendingNames(context.filesDir).isEmpty())
    }

    @Test
    fun `no attempt is made when the merged recording has no copy on the phone`() = runBlocking {
        dieWhilePublishingB()
        dao.upsert(dao.findByName(merged)!!.copy(localUri = null))

        repeat(2) { resume() }

        assertEquals(0, splits.get())
        assertEquals(0, UnMergeRun.attemptsOf(context.filesDir, merged))
        assertEquals(listOf(merged), UnMergeRun.pendingNames(context.filesDir))
        assertEquals(1, notices.size)
    }

    @Test
    fun `no attempt is made when the merged row is gone and a part was deleted`() = runBlocking {
        dieWhilePublishingB()
        dao.deleteByName(merged)

        repeat(2) { resume() }

        assertEquals(0, splits.get())
        assertEquals(listOf(merged), UnMergeRun.pendingNames(context.filesDir))
        assertEquals(1, notices.size)
        val text = notices.single().extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
        assertEquals("the joined recording is already gone, so the words must not say it is kept", context.getString(R.string.unmerge_resume_stuck_cleanup, merged), text)
    }

    // ---- fix 2: a call in progress postpones the resume without spending an attempt ----

    @Test
    fun `a call that is up when the app starts postpones the resume until it ends, without an attempt`() = runBlocking {
        dieWhilePublishingB()
        val reads = AtomicInteger()
        UpdateCallGate.readerOverride = { if (reads.incrementAndGet() <= 2) UpdateCallGate.Verdict.UP else UpdateCallGate.Verdict.FREE }

        resume()

        assertTrue("it waited for the call: ${reads.get()} reads", reads.get() >= 3)
        assertNull("it finished once the call was over", dao.findByName(merged))
        assertEquals(0, notices.size)
    }

    @Test
    fun `a call that never ends spends no attempt and shows nothing`() = runBlocking {
        dieWhilePublishingB()
        UpdateCallGate.readerOverride = { UpdateCallGate.Verdict.UP }

        repeat(2) { resume() }

        assertEquals(0, splits.get())
        assertEquals(0, UnMergeRun.attemptsOf(context.filesDir, merged))
        assertEquals(0, notices.size)
        assertEquals(0, ShadowToast.shownToastCount())
        assertEquals(listOf(merged), UnMergeRun.pendingNames(context.filesDir))
    }

    @Test
    fun `an unreadable call state is treated as a call, not as no call`() = runBlocking {
        dieWhilePublishingB()
        UpdateCallGate.readerOverride = { UpdateCallGate.Verdict.UNKNOWN }

        resume()

        assertEquals(0, splits.get())
        assertEquals(0, UnMergeRun.attemptsOf(context.filesDir, merged))
    }

    @Test
    fun `a call that starts after the parts are in deletes nothing, is postponed, and the next resume finishes it with no attempt lost`() = runBlocking {
        dieWhilePublishingB()
        var callUp = false
        UpdateCallGate.readerOverride = { if (callUp) UpdateCallGate.Verdict.UP else UpdateCallGate.Verdict.FREE }
        every { SafHelper.publishStagedRecording(any(), any(), partB, any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            callUp = true // the phone rings while the last part is being published
            val out = File(context.filesDir, "pub-" + thirdArg<String>())
            arg<File>(4).copyTo(out, overwrite = true)
            Uri.fromFile(out)
        }

        resume()

        assertNotNull("the merged recording is not touched during a call", dao.findByName(merged))
        verify(exactly = 0) { SafHelper.deleteDocument(any(), merged) }
        assertEquals("the postponed attempt is given back", 0, UnMergeRun.attemptsOf(context.filesDir, merged))
        assertEquals(0, notices.size)

        callUp = false
        resume()

        assertNull(dao.findByName(merged))
        assertTrue(UnMergeRun.pendingNames(context.filesDir).isEmpty())
    }

    @Test
    fun `a call that comes up between two parts publishes nothing more and gives the attempt back`() = runBlocking {
        dieWhilePublishingB()
        val reads = AtomicInteger()
        // free for the look before the attempt and the look before the cut; up at the look before part B is published
        UpdateCallGate.readerOverride = { if (reads.incrementAndGet() <= 2) UpdateCallGate.Verdict.FREE else UpdateCallGate.Verdict.UP }
        val publishedB = AtomicInteger()
        every { SafHelper.publishStagedRecording(any(), any(), partB, any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            publishedB.incrementAndGet()
            Uri.fromFile(File(context.filesDir, "pub-" + thirdArg<String>()))
        }

        resume()

        assertEquals("nothing is published during the call", 0, publishedB.get())
        assertEquals(0, UnMergeRun.attemptsOf(context.filesDir, merged))
        assertNotNull(dao.findByName(merged))
        assertEquals(0, notices.size)
    }

    // ---- fix 9 (L7): the freeze gate holds un-merge as it holds merge ----

    @Test
    fun `while the distribution is frozen an un-merge is refused, and the resume waits without an attempt`() = runBlocking {
        dieWhilePublishingB()
        mockkObject(DistributionFreeze)
        every { DistributionFreeze.active(any<Context>()) } returns true

        val manual = MergeService.unMerge(context, merged)
        resume()

        assertEquals(MergeService.Outcome.Refused(MergeFailure.FROZEN), manual)
        assertEquals(0, splits.get())
        assertEquals(0, UnMergeRun.attemptsOf(context.filesDir, merged))
        assertEquals(0, notices.size)
        assertNotNull(dao.findByName(merged))
    }
}
