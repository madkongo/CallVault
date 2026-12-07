/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import android.os.Parcel
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #432, ground rule 0: nothing on any path writes a [com.baba.callvault.data.health.CallOutcome] except through
 * [CallVerdict.judge], and the end of a call never reads a live setting. Source scans, because the service cannot be driven whole
 * in a unit test; each is paired with a behaviour test above for the same rule.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OneVerdictGuardTest {

    private val root: File = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }

    private fun sources(): List<File> = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private fun text(relative: String): String = File(root, relative).readText()

    @Test
    fun `only the verdict builds an outcome`() {
        val builds = Regex("""CallOutcome\.(Failed\(|Unverified\()|(?<!is )CallOutcome\.(Verified|NotConnected)\b""")
        val offenders = sources()
            .filterNot { it.path.contains("/services/recording/verdict/") || it.name == "CallOutcome.kt" }
            .filter { file ->
                val code = file.readLines().filterNot { l -> l.trimStart().startsWith("*") || l.trimStart().startsWith("//") || l.trimStart().startsWith("/*") }
                code.any { builds.containsMatchIn(it) }
            }
            .map { it.name }
        assertEquals("outcomes built outside the verdict: $offenders", emptyList<String>(), offenders)
    }

    @Test
    fun `the old outcome function is gone`() {
        assertFalse(sources().any { it.readText().contains("CallOutcomes.of(") })
    }

    @Test
    fun `path 2, the end of a carrier call never reads the live record-from-answer setting`() {
        val service = text("com/baba/callvault/services/recording/RecordingForegroundService.kt")
        assertFalse("N2-100: the setting may have changed since the start", service.contains("isRecordFromAnswerEnabled"))
        assertFalse(service.contains("connectedWhenRecorded"))
    }

    @Test
    fun `both end-of-call paths judge through the one verdict`() {
        assertTrue(text("com/baba/callvault/services/recording/RecordingForegroundService.kt").contains("CallVerdict.judge"))
        assertTrue(text("com/baba/callvault/services/recording/VoipRecordingCoordinator.kt").contains("CallVerdict.judge"))
    }

    @Test
    fun `path 2, the answer the recording started on travels in the start command and survives its parcel`() {
        val meta = RecordingMetadata("0501234567", RecordingDirection.OUTGOING).copy(startedAtAnswer = true)
        val parcel = Parcel.obtain()
        parcel.writeParcelable(meta, 0)
        parcel.setDataPosition(0)
        @Suppress("DEPRECATION")
        val back = parcel.readParcelable<RecordingMetadata>(RecordingMetadata::class.java.classLoader)!!
        parcel.recycle()
        assertTrue(back.startedAtAnswer)
        assertFalse(RecordingMetadata("0501234567", RecordingDirection.OUTGOING).startedAtAnswer)
    }

    @Test
    fun `the call-state dump is not asked for by the answer wait with a different shape`() {
        val manager = text("com/baba/callvault/services/call/CallSessionManager.kt")
        assertTrue("the answer wait sets the flag from the state it started on", manager.contains("AnswerWait.startedAtAnswer("))
    }

    // ---- round 2 ----

    private val service get() = text("com/baba/callvault/services/recording/RecordingForegroundService.kt")

    @Test
    fun `the verdict is judged once per call and handed down, not recomputed by each step`() {
        assertEquals("one judge call in the service", 1, Regex("""CallVerdict\.judge\(""").findAll(service).count())
        assertFalse("reportCarrierLevels asks for no verdict of its own", Regex("""\.verdict\(""").containsMatchIn(service))
    }

    @Test
    fun `the old whole-call silence report lines are gone, so two verdicts cannot disagree`() {
        assertFalse(service.contains("silence_check"))
        assertFalse(service.contains("part silent not judged"))
    }

    @Test
    fun `the after-call steps never fall back to a live field a new call may have reset`() {
        assertFalse(service.contains("?: captureStartedWallMs"))
    }

    @Test
    fun `the missed-call warnings are armed by any recorded call, not only a verified one`() {
        assertFalse(text("com/baba/callvault/services/recording/VoipRecordingCoordinator.kt").contains("read().lastVerifiedAt > 0L"))
        assertFalse(text("com/baba/callvault/data/health/SetupPrerequisites.kt").contains("read().lastVerifiedAt <= 0L"))
    }

    @Test
    fun `a stub is deleted only on a byte count the engine measured, never on a provider's reported length`() {
        assertTrue(service.contains("trustedSize"))
    }

    @Test
    fun `the call-log lookup cannot skip the after-call steps by throwing`() {
        assertTrue(service.contains("readConnectionFromCallLog") && service.contains("runCatching { readConnectionFromCallLog"))
    }

    @Test
    fun `the app-call coordinator no longer hardcodes the finish, the connection or the missing record`() {
        val voip = text("com/baba/callvault/services/recording/VoipRecordingCoordinator.kt")
        assertFalse(voip.contains("connection = Connection.Yes(0L), voip = VoipFacts"))
        assertTrue(voip.contains("AppCallVerdict."))
    }

    // ---- round 3 ----

    @Test
    fun `an app call's file is published before Microphone access is read, never after waiting on the shell`() {
        val voip = text("com/baba/callvault/services/recording/VoipRecordingCoordinator.kt")
        val evidence = voip.substringAfter("internal fun appCallEvidence(").substringBefore("private fun appCallOutcome(")
        assertFalse("appCallEvidence runs before the file is published", evidence.contains("readNow") || evidence.contains("refresh"))
        assertTrue("the read starts at the stop and the verdict joins it", voip.contains("MicPrivacy.readNow(") && voip.substringAfter("private fun appCallOutcome(").contains(".await("))
    }

    @Test
    fun `the call-log lookup puts the interrupt flag back`() {
        assertTrue(service.contains("Thread.currentThread().interrupt()"))
    }

    @Test
    fun `no test hook lives in the track's production code`() {
        assertFalse(text("com/baba/callvault/services/recording/verdict/CaptureLevelTrack.kt").contains("ForTest"))
    }

    // ---- round 4 ----

    @Test
    fun `the app-call mic reading is a read, never a cache fallback`() {
        val voip = text("com/baba/callvault/services/recording/VoipRecordingCoordinator.kt")
        val outcome = voip.substringAfter("private fun appCallOutcome(")
        assertTrue(voip.contains("MicPrivacy.readNow("))
        assertFalse(outcome.contains("refreshIfStale") || outcome.contains("MicPrivacy.refresh("))
    }

    @Test
    fun `the release read is stamped at the capture end and carrier wording uses the learned channel map`() {
        assertTrue(service.contains("captureEndElapsedMs()"))
        assertTrue(service.contains("NearChannel.resolve("))
    }

    @Test
    fun `the facts default says the near channel is unknown, not 0`() {
        assertTrue(text("com/baba/callvault/services/recording/verdict/CallFacts.kt").contains("val nearChannel: Int? = null"))
    }

    // ---- round 5 ----

    @Test
    fun `the learned near channel is read where the evidence is gathered, never while the call is being stopped on main`() {
        val stop = service.substringAfter("private fun stopRecordingSessionAndService(").substringBefore("    private fun ")
        assertFalse(stop.contains("learnedNearChannel()") || stop.contains("NearChannel.resolve("))
        assertTrue(service.substringAfter("private suspend fun gatherCallEvidence(").contains("NearChannel.resolve("))
    }

    @Test
    fun `an unreadable mic state is no reading at every site`() {
        val s = service
        assertTrue(s.contains("blockedOrNull()"))
        assertFalse("the release read must not map UNKNOWN to allowed", s.contains("state == MicPrivacy.State.BLOCKED"))
    }

    @Test
    fun `a restarted carrier capture after a Wi-Fi switch is not judged on the dial clock`() {
        assertTrue(service.contains("restartedMidCallAtStop && !appCallMix"))
        assertTrue("the stop-time copy of the live field", service.contains("val restartedMidCallAtStop = captureRestartedMidCall"))
    }

    // ---- round 6 ----

    @Test
    fun `the app-call mic read starts after the stop is confirmed, and the verdict only joins it`() {
        val voip = text("com/baba/callvault/services/recording/VoipRecordingCoordinator.kt")
        assertTrue(voip.contains("EndMicRead.start("))
        val outcome = voip.substringAfter("private fun appCallOutcome(").substringBefore("    /** The always-on outcome line")
        assertFalse("the verdict site must not start a read of its own", outcome.contains("MicPrivacy.readNow("))
        assertTrue(outcome.contains(".await("))
    }

    @Test
    fun `the carrier read is started at stop and joined after the late-finish wait`() {
        val stop = service.substringAfter("private fun stopRecordingSessionAndService(").substringBefore("    private fun ")
        assertTrue(stop.contains("EndMicRead.start("))
        assertTrue(service.contains("read.await(END_MIC_JOIN_MS)") && service.contains("EndMicRead.describe("))
    }

    @Test
    fun `a learned map never picks the wording and only the app path is certain`() {
        val v = text("com/baba/callvault/services/recording/verdict/CallVerdict.kt")
        assertTrue(v.contains("NEAR_CERTAIN"))
        assertTrue(text("com/baba/callvault/services/recording/verdict/AppCallVerdict.kt").contains("nearSource = CallFacts.NEAR_CERTAIN"))
    }
}
