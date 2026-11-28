/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** G10 §2.0 / r2 M1: a late interrupt of run A never reaches run B's native flag at the handover. */
class HandoverAbortTest {

    private lateinit var whisper: FakeNativeAbort

    @Before fun setUp() { whisper = FakeNativeAbort.install().first }
    @After fun tearDown() { EngineRuns.clearForTest() }

    @Test
    fun `A's interrupt racing A's handover-out and B's begin never sets B's native flag`() {
        val handover = EngineRuns.whisper
        val a = RunToken(RunKind.SWEEP, "a.ogg", RunEngine.ON_DEVICE)
        val b = RunToken(RunKind.TAP, "b.ogg", RunEngine.ON_DEVICE)
        handover.begin(a)
        val handedOver = CountDownLatch(1)
        // The other thread tries to hand the engine to B exactly between A's holder check and A's native write.
        whisper.beforeRequest = {
            whisper.beforeRequest = {}
            val next = Thread {
                handover.end(a)
                handover.begin(b)
                handedOver.countDown()
            }.apply { start() }
            // Under the lock the handover cannot happen now; an unlocked check-then-act would let it finish here.
            handedOver.await(300, TimeUnit.MILLISECONDS)
            next.let { }
        }

        a.interrupt(Interrupt.UserStop)
        assertTrue("the handover never completed", handedOver.await(5, TimeUnit.SECONDS))

        assertEquals(b, handover.holder)
        assertNull(b.interrupt)
        assertFalse("A's late Stop reached B's native flag", whisper.flag)
    }

    @Test
    fun `an interrupt after the holder left writes nothing native`() {
        val handover = EngineRuns.whisper
        val a = RunToken(RunKind.TAP, "a.ogg", RunEngine.ON_DEVICE)
        handover.begin(a)
        handover.end(a)
        val requestsBefore = whisper.requests

        a.interrupt(Interrupt.Delete(Interrupt.Delete.Scope.RECORDING))

        assertEquals(requestsBefore, whisper.requests)
        assertTrue(a.isTerminal)
    }

    @Test
    fun `a cloud token never touches a native flag`() {
        val cloud = RunToken(RunKind.TAP, "a.ogg", RunEngine.CLOUD)

        cloud.interrupt(Interrupt.UserStop)

        assertEquals(0, whisper.requests)
    }

    @Test
    fun `a native abort with the run's token clear is read as spurious, never as a failed pass`() {
        val token = RunToken(RunKind.SWEEP, "a.ogg", RunEngine.ON_DEVICE)
        EngineRuns.whisper.begin(token)
        whisper.flag = true // set by nobody this run asked
        val lines = mutableListOf<String>()

        val aborted = EngineAbortCheck.isInterrupted(token, EngineRuns.whisper) { lines.add(it.render()) }

        assertTrue(aborted)
        assertEquals(Interrupt.SystemStop(EngineAbortCheck.SPURIOUS_ABORT), token.interrupt)
        assertTrue(lines.single().contains("spurious native abort"))
        // And WhisperResult therefore never throws PassFailedException for that pass.
        WhisperResult.runPass(null, { EngineAbortCheck.isInterrupted(token, EngineRuns.whisper) {} }, 1, 1, {}) { -6 }
    }

    @Test
    fun `a native failure with the token and the flag clear is still a failed pass`() {
        val token = RunToken(RunKind.SWEEP, "a.ogg", RunEngine.ON_DEVICE)
        EngineRuns.whisper.begin(token)

        val aborted = EngineAbortCheck.isInterrupted(token, EngineRuns.whisper) {}

        assertFalse(aborted)
        assertNull(token.interrupt)
        val thrown = runCatching {
            WhisperResult.runPass(null, { EngineAbortCheck.isInterrupted(token, EngineRuns.whisper) {} }, 1, 1, {}) { -3 }
        }.exceptionOrNull()
        assertTrue(thrown is WhisperResult.PassFailedException)
    }

    @Test
    fun `a successful pass never asks whether the native flag was set`() {
        val token = RunToken(RunKind.SWEEP, "a.ogg", RunEngine.ON_DEVICE)
        EngineRuns.whisper.begin(token)
        whisper.flag = true
        var asked = 0

        WhisperResult.runPass(null, { asked++; EngineAbortCheck.isInterrupted(token, EngineRuns.whisper) {} }, 1, 1, {}) { 0 }

        assertEquals("rc = 0 must not be read as an abort", 0, asked)
        assertNull(token.interrupt)
    }
}
