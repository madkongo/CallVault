/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import java.util.concurrent.CyclicBarrier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** G10 §11 StickyAbortTest (H1, N2-118): a Stop is sticky, and no other run can clear it. */
class StickyAbortTest {

    private lateinit var whisper: FakeNativeAbort

    @Before fun setUp() { whisper = FakeNativeAbort.install().first }
    @After fun tearDown() { EngineRuns.clearForTest() }

    @Test
    fun `every interleaving of an interrupt with the handover-in ends with the flag set`() {
        repeat(2_000) {
            val token = RunToken(RunKind.TAP, "a.ogg", RunEngine.ON_DEVICE)
            val barrier = CyclicBarrier(2)
            val t1 = Thread { barrier.await(); EngineRuns.whisper.begin(token) }
            val t2 = Thread { barrier.await(); token.interrupt(Interrupt.UserStop) }
            t1.start(); t2.start(); t1.join(); t2.join()

            assertTrue("a Stop racing the handover was lost (iteration $it)", whisper.flag)
            EngineRuns.whisper.end(token)
        }
    }

    @Test
    fun `a second run cannot take the engine while the first holds the permit, so it cannot clear the first's Stop`() = runBlocking {
        val first = RunToken(RunKind.SWEEP, "a.ogg", RunEngine.ON_DEVICE)
        val second = RunToken(RunKind.TAP, "b.ogg", RunEngine.ON_DEVICE)
        val firstInside = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var secondBeganWhileFirstHeld = false

        val a = async(Dispatchers.Default) {
            HeavyModelPermit.withPermit(first) {
                EngineRuns.whisper.begin(first)
                firstInside.complete(Unit)
                releaseFirst.await()
                EngineRuns.whisper.end(first)
            }
        }
        firstInside.await()
        first.interrupt(Interrupt.UserStop)
        val b = async(Dispatchers.Default) {
            HeavyModelPermit.withPermit(second) {
                secondBeganWhileFirstHeld = !releaseFirst.isCompleted
                EngineRuns.whisper.begin(second)
                EngineRuns.whisper.end(second)
            }
        }
        delay(200)
        assertTrue("the second run's begin cleared the first run's Stop", whisper.flag)
        releaseFirst.complete(Unit)
        withTimeout(5_000) { a.await(); b.await() }

        assertFalse(secondBeganWhileFirstHeld)
        assertFalse("the first run's Stop leaked into the second", second.isInterrupted)
    }
}
