/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.AppCallNames
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.RecorderDiagnostics
import com.baba.callvault.server.echo.OpeningLine
import com.baba.callvault.server.encoder.FinishLine
import com.baba.callvault.services.recording.aftercall.AfterCallDecision
import com.baba.callvault.services.recording.echostart.FakeFixWorld
import com.baba.callvault.services.recording.echostart.OpeningFix
import com.baba.callvault.system.diagnostics.CallDecisionJournal
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.system.storage.FinishedCallLength
import com.baba.callvault.system.storage.LiveStagingFiles
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.TranscriptionScheduler
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * BabApps #698, design §6 tests 10, 11 and 13 through the coordinator's real call end: which of the recorder's answers a call is
 * judged by, that its start is corrected before the one publish, and that a call with nothing to correct is saved as before. Only
 * the world is faked: the recorder, the folder, the fix's phone, and the after-call steps that follow the publish.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipOpeningFixWiringTest {

    @get:Rule val isolatedDb = IsolatedDbRule()
    @get:Rule val workManagerRule = IsolatedWorkManagerRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val recordedBytes = ByteArray(4_000) { (it * 3).toByte() }
    private val publishedBytes = CopyOnWriteArrayList<List<Byte>>()
    private val finished = CountDownLatch(1)
    private val worlds = AtomicInteger()
    private val answersRead = AtomicInteger()
    private lateinit var world: FakeFixWorld
    private lateinit var staging: File
    @Volatile private var recorderSays: (Int) -> String = { "" }

    @Before
    fun setUp() {
        workManagerRule.start()
        RecorderDiagnostics.forgetTrustForTest()
        AppCallNames.resetForTest(app)
        AppPreferences(app).setMinDurationSeconds(0)
        PlayableFile.checkForTest = { true }
        world = FakeFixWorld(File(app.cacheDir, "echo_start"))
        OpeningFix.worldFor = { _, _ -> worlds.incrementAndGet(); world }
        val binder: IBinder = mockk(relaxed = true) { every { isBinderAlive } returns true }
        val recorder: IRecorderService = mockk(relaxed = true) {
            every { asBinder() } returns binder
            every { isRecording } returns false
            every { hostApkPath() } returns app.applicationInfo.sourceDir
            every { captureDiagnostics() } answers { recorderSays(answersRead.incrementAndGet()) }
        }
        mockkObject(RecorderConnection, SafHelper, AfterCallDecision, MetadataSidecar, FinishedCallLength, TranscriptionScheduler)
        every { RecorderConnection.service } returns recorder
        every {
            SafHelper.publishStagedRecording(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            publishedBytes += staging.readBytes().toList()
            Uri.parse("content://x/document/${thirdArg<String>()}")
        }
        every { SafHelper.fileSize(any(), any()) } returns 1_000L
        every { AfterCallDecision.tryHold(any(), any(), any(), any(), any()) } returns false
        coEvery {
            MetadataSidecar.writeIfEnabled(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns Unit
        coEvery { FinishedCallLength.waveformAndLength(any(), any(), any()) } returns Unit
        every { TranscriptionScheduler.transcribeAfterCallIfEnabled(any(), any()) } returns Unit
        every { AfterCallDecision.routeAtCallEnd(any(), any(), any(), any(), any()) } answers { finished.countDown(); true }
    }

    @After
    fun tearDown() {
        unmockkAll()
        PlayableFile.checkForTest = null
        OpeningFix.worldFor = DEFAULT_WORLD
        LiveStagingFiles.clearForTest()
        RecorderDiagnostics.forgetTrustForTest()
        AppCallNames.resetForTest(null)
        listOf("recording" to false, "pending" to null, "voipStartFinishId" to null, "discardLate" to null, "heldForAnswer" to false).forEach { (f, v) -> set(f, v) }
    }

    private fun set(field: String, value: Any?) =
        VoipRecordingCoordinator::class.java.getDeclaredField(field).apply { isAccessible = true }.set(null, value)

    /** An app call, capture [OWN], is being recorded. */
    private fun recordingACall() {
        staging = File(app.filesDir, "rec_stage_698.tmp").apply { writeBytes(recordedBytes) }
        LiveStagingFiles.register(staging)
        val name = "20261227_101500.000+0200_voip-WhatsApp.ogg"
        set(
            "pending",
            SafHelper.SafResult(
                uri = null, descriptor = ParcelFileDescriptor.open(staging, ParcelFileDescriptor.MODE_READ_ONLY), displayName = name,
                stagingFile = staging, folderUri = Uri.parse("content://tree/recordings"), fileName = name, mimeType = "audio/ogg",
            ),
        )
        set("voipStartFinishId", OWN)
        set("recording", true)
    }

    private fun assertPublishedOnce(bytes: ByteArray) {
        assertTrue("the call was finished\n${log()}", finished.await(30, TimeUnit.SECONDS))
        assertEquals("published once", 1, publishedBytes.size)
        assertEquals(bytes.toList(), publishedBytes.single())
        assertFalse("and its staged file is gone", staging.exists())
    }

    private fun log(): String = CallDecisionJournal.readForReport(app).orEmpty() + UsbDebuggingEvents.readForReport(app).orEmpty()

    private fun levels() = CaptureLevels.wireText(CaptureLevels(2, 60_000L, 3_000, 3_000))
    /** A health line the always-on log repeats, so the log says which answer the call was judged by. */
    private fun quiet(runs: Int) = "VoIP near quiet runs: $runs quiet runs (9 checks), Android says not silenced: no re-take; longest 800ms (4 checks)"
    private fun ready(id: Long = OWN) = OpeningLine.ready(OpeningLine.Ready(id, OpeningLine.Rule.A, 270, 215, ScrcpyAudioCodec.OPUS, 24_000, 1))
    private fun done(id: Long = OWN) = FinishLine.line(id, FinishLine.State.FINALISED, true, true)
    private fun busy(id: Long = OWN) = FinishLine.line(id, FinishLine.State.UNFINALISED, null, null)
    private fun text(vararg lines: String) = lines.joinToString("\n")
    private val nextCall get() = text(levels(), quiet(99), busy(OWN + 1))

    // ---- test 10 (H1, D15) ----

    @Test
    fun `test 10 a file finished at the first read is corrected, and the recorder is not asked again`() {
        // From the second read on the recorder answers for the next call.
        recorderSays = { if (it == 1) text(levels(), quiet(7), ready(), done()) else nextCall }
        recordingACall()
        VoipRecordingCoordinator.onCallEnded(app)
        assertPublishedOnce(FakeFixWorld.FIXED)
        assertEquals("one answer per call end", 1, answersRead.get())
        assertTrue(log(), "VoIP near quiet runs: 7 quiet runs" in log())
        assertFalse(log(), "99 quiet runs" in log())
        assertTrue(log(), "opening: ready id=$OWN rule=A delayMs=270" in log())
    }

    @Test
    fun `test 10 a file finished later is corrected, and its levels and health come from the answer that has them`() {
        // The next call was accepted meanwhile: the later answer holds only this call's finish and opening lines.
        recorderSays = { if (it == 1) text(levels(), quiet(7), busy()) else text(ready(), done()) }
        recordingACall()
        VoipRecordingCoordinator.onCallEnded(app)
        assertPublishedOnce(FakeFixWorld.FIXED)
        assertTrue(log(), "VoIP near quiet runs: 7 quiet runs" in log())
    }

    @Test
    fun `test 10 a later answer that has levels of its own is the one the call is judged by, as before`() {
        recorderSays = { if (it == 1) text(levels(), quiet(7), busy()) else text(levels(), quiet(8), done()) }
        recordingACall()
        VoipRecordingCoordinator.onCallEnded(app)
        assertPublishedOnce(recordedBytes)
        assertTrue(log(), "VoIP near quiet runs: 8 quiet runs" in log())
        assertEquals(0, worlds.get())
    }

    @Test
    fun `test 10 the recorder's last health lines are kept when its later answer has no levels`() {
        recorderSays = { if (it == 1) text(levels(), quiet(7), busy()) else text(quiet(8), done()) }
        recordingACall()
        VoipRecordingCoordinator.onCallEnded(app)
        assertPublishedOnce(recordedBytes)
        assertTrue(log(), "VoIP near quiet runs: 8 quiet runs" in log())
        assertFalse(log(), "VoIP near quiet runs: 7 quiet runs" in log())
    }

    @Test
    fun `test 10 an opening line lost to the next call's answer is told`() {
        // The next call was accepted before this one's file was done: only its finish line is left, marked as an earlier call's.
        recorderSays = { if (it == 1) text(levels(), quiet(7), busy()) else text(nextCall, FinishLine.previous(done())) }
        recordingACall()
        VoipRecordingCoordinator.onCallEnded(app)
        assertPublishedOnce(recordedBytes)
        assertEquals(0, worlds.get())
        assertTrue(log(), "echo start: kept as recorded, reason=line-lost" in log())
        assertFalse("judged by its own answer\n${log()}", "99 quiet runs" in log())
    }

    // ---- test 30 (r5, D26) ----

    /** A call that was recorded for 40 minutes, 10 of them paused: its file holds 30, and the fix gets the time for those. */
    private fun assertGetsTheCallsTime() {
        val asked = CopyOnWriteArrayList<Long?>()
        mockkObject(OpeningFix.Companion)
        every { OpeningFix.limitFor(any(), any()) } answers { asked += secondArg<Long?>(); callOriginal() }
        recordingACall()
        val clock = VoipRecordingCoordinator::class.java.getDeclaredField("clock").apply { isAccessible = true }.get(null) as RecordingClock
        clock.start()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(20))
        clock.pause()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        clock.resume()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        VoipRecordingCoordinator.onCallEnded(app)
        assertPublishedOnce(FakeFixWorld.FIXED)
        assertEquals("one limit per fix", 1, asked.size)
        assertTrue("$asked", (asked.single() ?: -1L) in 1_800_000L..1_810_000L)
    }

    @Test
    fun `test 30 a long call finished at the first read gets the time of its recording`() {
        recorderSays = { text(levels(), ready(), done()) }
        assertGetsTheCallsTime()
    }

    @Test
    fun `test 30 a long call finished later gets the time of its recording`() {
        recorderSays = { if (it == 1) text(levels(), quiet(7), busy()) else text(ready(), done()) }
        assertGetsTheCallsTime()
    }

    // ---- test 11 ----

    @Test
    fun `test 11 the correction runs off the thread that ended the call`() {
        recorderSays = { text(levels(), ready(), done()) }
        recordingACall()
        VoipRecordingCoordinator.onCallEnded(app)
        assertPublishedOnce(FakeFixWorld.FIXED)
        assertFalse("the call-end thread did fix work", Thread.currentThread() in world.threads)
    }

    @Test
    fun `test 11 a call that is not kept is dropped at once, and nothing is asked for it`() {
        val drops = listOf<Pair<String, () -> Unit>>(
            "never connected" to { VoipRecordingCoordinator.onCallEnded(app, neverConnected = true) },
            "unanswered" to { set("heldForAnswer", true); VoipRecordingCoordinator.onCallEnded(app) },
            "ignored caller" to { set("discardLate", VoipOutcome.Reason.CALLER_IGNORED); VoipRecordingCoordinator.onCallEnded(app) },
        )
        recorderSays = { text(levels(), ready(), done()) }
        for ((what, end) in drops) {
            recordingACall()
            end()
            assertFalse("$what: deleted before the call end returned", staging.exists())
        }
        assertEquals("no fix was even begun", 0, worlds.get())
        assertEquals(0, publishedBytes.size)
    }

    // ---- the untouched path ----

    private fun assertSavedAsRecorded(vararg openingLines: String) {
        recorderSays = { text(levels(), *openingLines, done()) }
        recordingACall()
        VoipRecordingCoordinator.onCallEnded(app)
        assertPublishedOnce(recordedBytes)
        assertEquals("no fix was begun", 0, worlds.get())
        assertEquals("nor another question asked", 1, answersRead.get())
        assertFalse("nor a wait", LiveStagingFiles.isLive(staging))
    }

    @Test fun `an older recorder's call is saved as recorded`() = assertSavedAsRecorded()

    @Test fun `a call without a late copy is saved as recorded`() = assertSavedAsRecorded(OpeningLine.NONE)

    @Test fun `a call whose copy was dropped is saved as recorded`() = assertSavedAsRecorded(OpeningLine.DROPPED, OpeningLine.off(OpeningLine.Off.MEMORY))

    @Test fun `a delay that settled too late leaves the call as recorded`() = assertSavedAsRecorded(OpeningLine.late(OWN, 270, 61_000))

    @Test
    fun `an offer that is not this call's is not taken, and the log says so`() {
        assertSavedAsRecorded(ready(OWN + 1))
        assertTrue(log(), "echo start: kept as recorded, reason=line" in log())
    }

    @Test
    fun `whatever goes wrong in the correction, the recording is published once as it was recorded`() {
        world.onEncode = { throw OutOfMemoryError() }
        recorderSays = { text(levels(), ready(), done()) }
        recordingACall()
        VoipRecordingCoordinator.onCallEnded(app)
        assertPublishedOnce(recordedBytes)
        assertTrue(log(), "echo start: kept as recorded, reason=error (OutOfMemoryError" in log())
    }

    @Test
    fun `a correction that cannot even be set up does not stop the publish`() {
        OpeningFix.worldFor = { _, _ -> throw IllegalStateException("x") }
        recorderSays = { text(levels(), ready(), done()) }
        recordingACall()
        VoipRecordingCoordinator.onCallEnded(app)
        assertPublishedOnce(recordedBytes)
    }

    // ---- test 13 ----

    @Test
    fun `test 13 an app call ended for a phone call is saved as recorded, and the log says why`() {
        recorderSays = { text(levels(), ready(), done()) }
        recordingACall()
        VoipRecordingCoordinator.endInBackground(app)
        assertPublishedOnce(recordedBytes)
        assertEquals("nothing may compete with the phone call's recording", 0, worlds.get())
        assertTrue(log(), "echo start: kept as recorded, reason=phone-call" in log())
    }

    private companion object {
        const val OWN = 41L
        val DEFAULT_WORLD = OpeningFix.worldFor
    }
}
