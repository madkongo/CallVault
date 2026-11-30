/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

/** G04-C (N2-035, N2-070): a pairing handshake runs under a deadline on its own worker, and every ending without a pairing has an outcome. */
class PairingRunTest {

    @org.junit.Before
    fun clean() {
        BoundedCall.forgetForTest()
        val deadline = System.nanoTime() + 5_000_000_000L
        while (PairingRun.liveCount() > 0 && System.nanoTime() < deadline) Thread.sleep(10) // workers of an earlier test end once released
    }

    @Test
    fun `a handshake that answers true pairs`() {
        assertEquals(PairingRun.Result.Paired, PairingRun.run(5_000) { true })
    }

    @Test
    fun `a handshake that answers false is a rejected code`() {
        val result = PairingRun.run(5_000) { false }
        assertEquals(PairingRun.Result.Rejected, result)
        assertEquals(PairingOutcome.WRONG_CODE, PairingOutcome.of(result))
    }

    @Test
    fun `a handshake that throws is reported with its error, never its message`() {
        val result = PairingRun.run(5_000) { throw java.io.IOException("secret detail") }
        assertTrue(result is PairingRun.Result.Threw)
        assertEquals(PairingOutcome.DID_NOT_FINISH, PairingOutcome.of(result))
    }

    @Test
    fun `a socket that never answers is cut at the budget and the caller is released`() {
        val never = CountDownLatch(1)
        try {
            val result = PairingRun.run(100) { never.await(); true }
            assertEquals("an untimed socket ends as TimedOut, not as a hang", PairingRun.Result.TimedOut, result)
            assertEquals(PairingOutcome.DID_NOT_FINISH, PairingOutcome.of(result))
        } finally {
            never.countDown()
        }
    }

    @Test
    fun `a late answer after the budget is never used`() {
        val release = CountDownLatch(1)
        val result = PairingRun.run(50) { release.await(); true }
        release.countDown()
        assertEquals(PairingRun.Result.TimedOut, result)
    }

    /** A handshake stuck in a blocking socket read: the interrupt does not wake it, only [release] ends it. */
    private fun stuck(release: java.util.concurrent.atomic.AtomicBoolean): () -> Boolean =
        { while (!release.get()) { try { Thread.sleep(5) } catch (_: InterruptedException) { } }; true }

    @Test
    fun `a try again after a hung handshake starts a fresh one`() {
        // N2-035 (r1): the hung worker ignores the interrupt and keeps running; pairing must not stay unavailable for the process.
        val release = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            assertEquals(PairingRun.Result.TimedOut, PairingRun.run(50, pair = stuck(release)))
            assertEquals(PairingRun.Result.Paired, PairingRun.run(1_000) { true })
            assertEquals(PairingRun.Result.Rejected, PairingRun.run(1_000) { false })
        } finally {
            release.set(true)
        }
    }

    @Test
    fun `leaked handshakes are bounded, then a run is Busy until one ends`() {
        val release = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            repeat(PairingRun.MAX_ABANDONED) { assertEquals(PairingRun.Result.TimedOut, PairingRun.run(30, pair = stuck(release))) }
            assertEquals(PairingRun.Result.Busy, PairingRun.run(1_000) { true })
            assertEquals("a busy run says to close and reopen the app", PairingOutcome.STUCK, PairingOutcome.of(PairingRun.Result.Busy))
            release.set(true)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (PairingRun.liveCount() > 0 && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals("once the hung ones end a run starts again", PairingRun.Result.Paired, PairingRun.run(1_000) { true })
        } finally {
            release.set(true)
        }
    }

    @Test
    fun `concurrent runs never start more hung handshakes than the cap`() {
        val release = java.util.concurrent.atomic.AtomicBoolean(false)
        val started = java.util.concurrent.atomic.AtomicInteger()
        val go = CountDownLatch(1)
        val threads = (1..12).map {
            Thread { go.await(); PairingRun.run(30) { started.incrementAndGet(); stuck(release)() } }.apply { isDaemon = true; start() }
        }
        try {
            go.countDown()
            threads.forEach { it.join(5_000) }
            assertTrue("started ${started.get()} handshakes, cap is ${PairingRun.MAX_ABANDONED}", started.get() <= PairingRun.MAX_ABANDONED)
        } finally {
            release.set(true)
        }
    }

    @Test
    fun `a pairing has no failure outcome`() {
        assertNull(PairingOutcome.of(PairingRun.Result.Paired))
    }
}
