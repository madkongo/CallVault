/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** G10 §2.0 / §11 RunTokenTest and InterruptKindsTest (the EngineRuns half): one identity per run, sticky, never downgraded. */
class RunTokenTest {

    @Before fun setUp() { FakeNativeAbort.install(); TranscriptionRunGate.reset() }
    @After fun tearDown() { EngineRuns.clearForTest(); TranscriptionRunGate.reset() }

    private fun token(kind: RunKind, name: String, engine: RunEngine = RunEngine.ON_DEVICE, workId: UUID? = null) =
        RunToken(kind, name, engine, workId).also(EngineRuns::register)

    @Test
    fun `the strongest reason wins and is never downgraded`() {
        val t = token(RunKind.TAP, "a.ogg")

        t.interrupt(Interrupt.Yield(YieldReason.CALL))
        t.interrupt(Interrupt.SystemStop("x"))
        t.interrupt(Interrupt.UserStop)
        t.interrupt(Interrupt.SystemStop("late"))
        t.interrupt(Interrupt.Yield(YieldReason.HOT))

        assertEquals(Interrupt.UserStop, t.interrupt)
        t.interrupt(Interrupt.Delete(Interrupt.Delete.Scope.RECORDING))
        t.interrupt(Interrupt.UserStop)
        assertEquals(Interrupt.Delete(Interrupt.Delete.Scope.RECORDING), t.interrupt)
        assertTrue(t.isTerminal)
    }

    @Test
    fun `a system stop or a yield is never terminal`() {
        val stop = token(RunKind.AFTER_CALL, "a.ogg").apply { interrupt(Interrupt.SystemStop("constraint")) }
        val yielded = token(RunKind.SWEEP, "b.ogg").apply { interrupt(Interrupt.Yield(YieldReason.SAVER)) }

        assertTrue(stop.isInterrupted)
        assertFalse(stop.isTerminal)
        assertFalse(yielded.isTerminal)
    }

    @Test
    fun `interruptFor reaches only the matching names`() {
        val a = token(RunKind.TAP, "a.ogg")
        val b = token(RunKind.SWEEP, "b.ogg")

        EngineRuns.interruptFor(listOf("a.ogg"), RunKind.ALL, Interrupt.Delete(Interrupt.Delete.Scope.RECORDING))

        assertTrue(a.isInterrupted)
        assertNull("another recording's run was interrupted", b.interrupt)
    }

    @Test
    fun `a transcription Stop never reaches the summary or the clip of the same recording`() {
        val tap = token(RunKind.TAP, "a.ogg")
        val summary = token(RunKind.SUMMARY, "a.ogg", RunEngine.LLAMA)
        val clip = token(RunKind.CLIP, "a.ogg")

        EngineRuns.interruptFor(listOf("a.ogg"), RunKind.TRANSCRIPTION, Interrupt.UserStop)

        assertEquals(Interrupt.UserStop, tap.interrupt)
        assertNull(summary.interrupt)
        assertNull(clip.interrupt)
    }

    @Test
    fun `a recording delete reaches every kind of run of that recording`() {
        val runs = RunKind.entries.map { token(it, "a.ogg", if (it == RunKind.SUMMARY) RunEngine.LLAMA else RunEngine.ON_DEVICE) }

        EngineRuns.interruptFor(listOf("a.ogg"), RunKind.ALL, Interrupt.Delete(Interrupt.Delete.Scope.RECORDING))

        runs.forEach { assertTrue("${it.kind} was not reached", it.interrupt is Interrupt.Delete) }
    }

    @Test
    fun `interruptWork reaches only the tokens of that work request`() {
        val mine = UUID.randomUUID()
        val a = token(RunKind.SWEEP, "a.ogg", workId = mine)
        val b = token(RunKind.TAP, "b.ogg", workId = UUID.randomUUID())

        EngineRuns.interruptWork(mine, Interrupt.SystemStop("stopReason=1"))

        assertTrue(a.isInterrupted)
        assertFalse(b.isInterrupted)
    }

    @Test
    fun `interruptDecoding reaches only the gate-tracked decoding runs, cloud included`() {
        val decodingDevice = UUID.randomUUID()
        val decodingCloud = UUID.randomUUID()
        val waiting = UUID.randomUUID()
        TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.SWEEP, decodingDevice)
        TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.TAP, decodingCloud)
        val device = token(RunKind.SWEEP, "a.ogg", workId = decodingDevice)
        val cloud = token(RunKind.TAP, "b.ogg", RunEngine.CLOUD, workId = decodingCloud)
        val prelude = token(RunKind.AFTER_CALL, "c.ogg", workId = waiting)
        val summary = token(RunKind.SUMMARY, "d.ogg", RunEngine.LLAMA, workId = decodingDevice)

        EngineRuns.interruptDecoding(Interrupt.UserStop)

        assertTrue(device.isInterrupted)
        assertTrue("the pill missed a cloud run between passes (r2 M2)", cloud.isInterrupted)
        assertFalse("a worker in its prelude holds no gate slot", prelude.isInterrupted)
        assertFalse(summary.isInterrupted)
    }

    @Test
    fun `run ids are random and never zero, process ids are distinct`() {
        val a = token(RunKind.TAP, "a.ogg")
        val b = token(RunKind.TAP, "a.ogg")

        assertTrue(a.runId != 0L && b.runId != 0L && a.runId != b.runId)
        assertTrue(a.id != b.id)
    }
}
