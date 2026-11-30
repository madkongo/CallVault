/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.DriveTempCopy
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G10 §7.5 "Tap" / §11 (G10-F2, #216): a tap on a call that is only in Drive downloads a temporary copy, transcribes it, and
 * removes it on EVERY exit. After-call and sweep runs never download. Through the real runner, catalog and DB; only the Drive
 * read and the decode are scripted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RunnerDriveDownloadTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        QueueTestKit.reset(context, rows = listOf(NAME), catalogued = listOf(NAME))
        DriveTempCopy.root(context).deleteRecursively()
        RenameForwarding.catalogContains = { _, _ -> true }
    }

    @After
    fun tearDown() {
        DriveTempCopy.root(context).deleteRecursively()
        QueueTestKit.reset(context, rows = listOf(NAME), catalogued = listOf(NAME))
    }

    private suspend fun driveOnly() =
        RecordingCatalog.markDrive(context, NAME, "content://drive/$NAME".toUri(), 10L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)

    private class Script(val outcome: (File) -> DriveTempCopy.Outcome) {
        val fetched = mutableListOf<File>()
        val decodedUris = mutableListOf<Uri>()
        var tempExistedWhileDecoding = false
    }

    private fun runner(
        script: Script,
        told: MutableList<TranscriptNotice.Outcome> = mutableListOf(),
        decode: (Uri) -> List<TranscriptSegment> = { listOf(TranscriptSegment(0, 1, "words")) },
    ): TranscriptionRunner {
        val runner = TranscriptionRunner(context, onFinished = { _, outcome -> told += outcome }) { _, uri, _, _, _, _, _ ->
            script.decodedUris += uri
            script.tempExistedWhileDecoding = uri.path?.let { File(it).exists() } ?: false
            decode(uri)
        }
        runner.driveFetch = { _, dest, _, _ ->
            script.fetched += dest
            script.outcome(dest)
        }
        return runner
    }

    private fun copyThere(dest: File): DriveTempCopy.Outcome {
        dest.parentFile!!.mkdirs()
        dest.writeBytes(ByteArray(64) { 1 })
        return DriveTempCopy.Outcome.Ready(dest, 64L)
    }

    private suspend fun run(runner: TranscriptionRunner, kind: RunKind) =
        runner.runOne("small-q5_1", "/models/small.bin", "en", NAME, request = RunRequest(kind))

    private fun tempFiles(): List<File> = DriveTempCopy.root(context).walkTopDown().filter { it.isFile }.toList()

    @Test
    fun `a tap on a Drive-only call downloads it, transcribes the copy and removes the copy`() = runBlocking {
        driveOnly()
        val script = Script(::copyThere)

        val stored = run(runner(script), RunKind.TAP)

        assertTrue("the tap did not end in a transcript", stored)
        assertEquals(1, script.fetched.size)
        assertEquals("the decoder read the downloaded copy", script.fetched.single().toUri().path, script.decodedUris.single().path)
        assertTrue("the copy existed while decoding", script.tempExistedWhileDecoding)
        assertEquals(TranscriptState.DONE, TranscriptDatabase.get(context).transcriptDao().findTranscript(NAME)?.state)
        assertEquals("the temp copy was left behind", emptyList<File>(), tempFiles())
    }

    @Test
    fun `an on-device model is never started when the download fails, and the row says why`() = runBlocking {
        driveOnly()
        val told = mutableListOf<TranscriptNotice.Outcome>()
        val script = Script { DriveTempCopy.Outcome.NotReady(DriveTempCopy.Failure.COULD_NOT_READ) }
        val runner = runner(script, told)

        val stored = run(runner, RunKind.TAP)

        assertFalse(stored)
        assertTrue("decoded something that was never downloaded", script.decodedUris.isEmpty())
        val row = TranscriptDatabase.get(context).transcriptDao().findTranscript(NAME)
        assertEquals(TranscriptState.FAILED, row?.state)
        assertEquals(RunnerSkipLines.FAILED_DRIVE_DOWNLOAD, row?.errorMessage)
        assertEquals(listOf(TranscriptNotice.Outcome.Failed), told)
        assertTrue(QueueTestKit.timeline(context).contains("Drive copy could not be fetched"))
        assertEquals(emptyList<File>(), tempFiles())
    }

    @Test
    fun `a phone too full for the copy fails the same way`() = runBlocking {
        driveOnly()
        val script = Script { DriveTempCopy.Outcome.NotReady(DriveTempCopy.Failure.NO_SPACE) }

        assertFalse(run(runner(script), RunKind.TAP))

        assertEquals(RunnerSkipLines.FAILED_DRIVE_DOWNLOAD, TranscriptDatabase.get(context).transcriptDao().findTranscript(NAME)?.errorMessage)
    }

    @Test
    fun `a stop during the download writes no failure and decodes nothing`() = runBlocking {
        driveOnly()
        val script = Script { DriveTempCopy.Outcome.Interrupted }

        assertFalse(run(runner(script), RunKind.TAP))

        assertTrue(script.decodedUris.isEmpty())
        assertNotFailedWithDownloadCause()
        assertEquals(emptyList<File>(), tempFiles())
    }

    @Test
    fun `a worker stop while the provider gives no bytes ends the run at once, not at the 30 minute cap (G10-F2 r1)`() = runBlocking {
        driveOnly()
        val inFetch = java.util.concurrent.CountDownLatch(1)
        val never = java.util.concurrent.CountDownLatch(1)
        val script = Script { inFetch.countDown(); never.await(); DriveTempCopy.Outcome.NotReady(DriveTempCopy.Failure.COULD_NOT_READ) }
        val stopNow = java.util.concurrent.atomic.AtomicBoolean(false)
        val runner = runner(script)

        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async {
            runner.runOne("small-q5_1", "/models/small.bin", "en", NAME, shouldStop = { stopNow.get() }, request = RunRequest(RunKind.TAP))
        }
        assertTrue(inFetch.await(10, java.util.concurrent.TimeUnit.SECONDS))
        stopNow.set(true)

        val ended = kotlinx.coroutines.withTimeoutOrNull(15_000L) { job.await() }
        never.countDown()
        assertEquals("the run is still waiting on the provider", false, ended)
        assertTrue(script.decodedUris.isEmpty())
        assertNotFailedWithDownloadCause()
        assertEquals(emptyList<File>(), tempFiles())
    }

    @Test
    fun `cancelling the worker while the provider gives no bytes ends the run (G10-F2 r1)`() = runBlocking {
        driveOnly()
        val inFetch = java.util.concurrent.CountDownLatch(1)
        val never = java.util.concurrent.CountDownLatch(1)
        val script = Script { inFetch.countDown(); never.await(); DriveTempCopy.Outcome.NotReady(DriveTempCopy.Failure.COULD_NOT_READ) }
        val runner = runner(script)

        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async {
            runner.runOne("small-q5_1", "/models/small.bin", "en", NAME, request = RunRequest(RunKind.TAP))
        }
        assertTrue(inFetch.await(10, java.util.concurrent.TimeUnit.SECONDS))
        job.cancel()

        val ended = kotlinx.coroutines.withTimeoutOrNull(15_000L) { job.join(); true }
        never.countDown()
        assertEquals("the cancel did not reach the blocked download", true, ended)
        assertEquals(emptyList<File>(), tempFiles())
    }

    @Test
    fun `the temp copy is removed when the decode throws`() = runBlocking {
        driveOnly()
        val script = Script(::copyThere)

        run(runner(script, decode = { error("cannot decode") }), RunKind.TAP)

        assertEquals(1, script.decodedUris.size)
        assertEquals("the temp copy outlived a failed decode", emptyList<File>(), tempFiles())
    }

    @Test
    fun `after-call and sweep runs never download`() = runBlocking {
        driveOnly()
        for (kind in listOf(RunKind.AFTER_CALL, RunKind.SWEEP)) {
            val script = Script(::copyThere)

            assertFalse(run(runner(script), kind))

            assertTrue("$kind downloaded", script.fetched.isEmpty())
            assertTrue(script.decodedUris.isEmpty())
        }
        assertNull("an unattended run writes no failure", TranscriptDatabase.get(context).transcriptDao().findTranscript(NAME))
    }

    @Test
    fun `a call that is on the phone is never fetched`() = runBlocking {
        RecordingCatalog.recordLocal(context, NAME, "content://device/$NAME".toUri(), 10L, 5L, RecordingOrigin.RECORDED)
        RecordingCatalog.markDrive(context, NAME, "content://drive/$NAME".toUri(), 10L, deleteLocalAfter = false, origin = RecordingOrigin.RECORDED)
        val script = Script(::copyThere)

        run(runner(script), RunKind.TAP)

        assertTrue(script.fetched.isEmpty())
    }

    private fun assertNotFailedWithDownloadCause() = runBlocking {
        // The harness starts with no row for the call, and a stop writes none: nothing says "failed".
        assertNull(TranscriptDatabase.get(context).transcriptDao().findTranscript(NAME))
    }

    private companion object {
        const val NAME = "20261120_101500_in_drive.ogg"
    }
}
