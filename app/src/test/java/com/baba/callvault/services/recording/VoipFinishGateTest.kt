package com.baba.callvault.services.recording

import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.FinishLine
import com.baba.callvault.services.recording.verdict.FinishState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BabApps #432 round 2, B1-1 (HIGH): an app-call file is never published or deleted before its finish is final. The coordinator
 * waits off main, bounded at 7 s (EncoderPump.finish's 5 s worst case + 2 s), publishes only a FINALISED and playable file, and
 * otherwise keeps ONE raw copy in waiting storage. Nothing is deleted.
 */
class VoipFinishGateTest {

    private fun line(state: FinishLine.State, id: Long = 3) = FinishLine.line(id, state, state == FinishLine.State.FINALISED, state == FinishLine.State.FINALISED)

    @Test
    fun `the bound is the pump's worst case plus a 2 s margin`() {
        assertEquals(5_000L, EncoderPump.FINISH_WORST_MS)
        assertEquals(7_000L, VoipFinishGate.BOUND_MS)
    }

    @Test
    fun `an AAC file whose end of stream takes 5 s is waited for and comes back FINALISED`() {
        val clock = longArrayOf(0L)
        val out = VoipFinishGate.await(
            read = { if (clock[0] >= 5_000L) line(FinishLine.State.FINALISED) else line(FinishLine.State.UNFINALISED) },
            id = 3L, pollMs = 500L, now = { clock[0] }, sleep = { clock[0] += it },
        )
        assertEquals(FinishState.FINALISED, RecorderFinish.atRelease(out).state)
        assertTrue(clock[0] in 5_000L..5_500L)
    }

    @Test
    fun `a recorder that never finishes, or never answers, ends at the bound and the file is kept raw, not published`() {
        val clock = longArrayOf(0L)
        val out = VoipFinishGate.await(read = { null }, id = 3L, pollMs = 500L, now = { clock[0] }, sleep = { clock[0] += it })
        assertTrue(clock[0] >= VoipFinishGate.BOUND_MS)
        assertEquals(VoipFinishGate.Action.KEEP_RAW_WAITING, VoipFinishGate.decide(RecorderFinish.atRelease(out).state, playable = true))
    }

    @Test
    fun `only a FINALISED and playable file is published, anything else is one raw copy kept`() {
        assertEquals(VoipFinishGate.Action.PUBLISH, VoipFinishGate.decide(FinishState.FINALISED, playable = true))
        assertEquals(VoipFinishGate.Action.KEEP_RAW_WAITING, VoipFinishGate.decide(FinishState.FINALISED, playable = false))
        assertEquals(VoipFinishGate.Action.KEEP_RAW_WAITING, VoipFinishGate.decide(FinishState.UNFINALISED, playable = true))
        assertEquals(VoipFinishGate.Action.KEEP_RAW_WAITING, VoipFinishGate.decide(FinishState.FAILED_RAW_KEPT, playable = true))
        // An older recorder sends no line: nothing to wait for; published only when the file plays, as before this branch.
        assertEquals(VoipFinishGate.Action.PUBLISH, VoipFinishGate.decide(FinishState.UNKNOWN, playable = true))
        assertEquals(VoipFinishGate.Action.KEEP_RAW_WAITING, VoipFinishGate.decide(FinishState.UNKNOWN, playable = false))
    }

    @Test
    fun `onCallEnded publishes, deletes, moves and ends the session only after the gate`() {
        val f = listOf(File("src/main/java/com/baba/callvault/services/recording/VoipRecordingCoordinator.kt"), File("app/src/main/java/com/baba/callvault/services/recording/VoipRecordingCoordinator.kt")).first { it.isFile }
        val src = f.readText()
        val before = src.substringAfter("fun onCallEnded(").substringBefore("private fun finishCallEnd(")
        listOf("publishStagedRecording", "deleteStaged(", "noteSessionEnded", "WaitingRecordings.", "keepWaiting(", "discardStarted(").forEach {
            assertTrue("$it must not run before the finish gate", !before.contains(it))
        }
        assertTrue(src.contains("LiveStagingFiles.register("))
    }

    @Test
    fun `an unfinished app call is left in staging for the rescue, never adopted as finished`() {
        val f = listOf(File("src/main/java/com/baba/callvault/services/recording/VoipRecordingCoordinator.kt"), File("app/src/main/java/com/baba/callvault/services/recording/VoipRecordingCoordinator.kt")).first { it.isFile }
        val body = f.readText().substringAfter("private fun keepRawUnfinished(").substringBefore("\n    }\n")
        assertTrue(!body.contains("finished = true"))
        assertTrue(!body.contains("WaitingRecordings.adopt"))
    }
}
