/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #569 r7, design D9 (T51, T62): the real watch thread under a throw. `readMode` throwing is already caught inside the read (it is a
 * null sample), so the throw comes from the world clock, on the watch thread only: the asker's clock never throws. Every wait is bounded.
 */
class DirectModeWatchRestartTest {
    private val log = CaptureRecoveryLog { "test" }
    private fun ms() = System.nanoTime() / 1_000_000L
    private fun onWatchThread() = Thread.currentThread().name == DirectModeWatch.THREAD_NAME

    private fun watch(clock: () -> Long, reads: AtomicInteger = AtomicInteger()) = DirectModeWatch(
        readMode = { reads.incrementAndGet(); ModeReadResult(CallMode.IN_CALL, null) },
        readWitness = { Witness(true, null, null, "shell") },
        clock = clock,
        hasComposite = true,
        log = log,
        budget = StuckBudgetImpl(),
    )

    /** Asks every 10 ms, about one decision point, until [done] says yes or 5 s pass; returns the last answer. */
    private fun askUntil(w: DirectModeWatch, done: (ModeAnswer) -> Boolean): ModeAnswer {
        val since = ms()
        val end = since + 5_000L
        var a: ModeAnswer = ModeAnswer.Pending
        while (ms() < end) {
            a = w.ask(AskKind.DECISION, since, ms(), since)
            if (done(a)) return a
            Thread.sleep(10)
        }
        return a
    }

    @Test
    fun `T51 a watch thread that throws every time is restarted twice, then every ask answers died, and nothing reaches the default handler`() {
        val uncaught = AtomicReference<Throwable?>(null)
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.set(e) }
        try {
            val w = watch({ if (onWatchThread()) throw Error("clock") else ms() })
            w.start()

            val last = askUntil(w) { it is ModeAnswer.Unreadable && it.why == "died" }
            Thread.sleep(50)
            val again = w.ask(AskKind.RESUME, ms(), ms(), ms())
            w.finish()

            assertEquals("died", (last as? ModeAnswer.Unreadable)?.why)
            assertEquals("died", (again as? ModeAnswer.Unreadable)?.why)
            val text = log.drain()
            assertTrue(text, text.contains("direct mode=read=died"))
            assertTrue(text, text.contains("count=3"))
            assertNull("a throw never reaches the default handler", uncaught.get())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    @Test
    fun `T62 a watch thread that throws once is started again by the next ask, which then gets a fresh IN_CALL answer, and the line says restarted`() {
        val reads = AtomicInteger()
        val thrown = AtomicInteger()
        val w = watch({ if (onWatchThread() && reads.get() == 3 && thrown.compareAndSet(0, 1)) throw Error("clock") else ms() }, reads)
        w.start()
        w.demand(true)

        val end = ms() + 5_000L
        while (thrown.get() == 0 && ms() < end) Thread.sleep(10)
        val answer = askUntil(w) { it is ModeAnswer.Fresh }
        w.finish()

        assertEquals("the thread threw once", 1, thrown.get())
        val fresh = answer as? ModeAnswer.Fresh
        assertTrue("a new thread read again: $answer", fresh != null && fresh.verdict == CallModeGate.Verdict.OPEN)
        val text = log.drain()
        assertTrue(text, text.contains("direct mode=read=restarted"))
    }
}
