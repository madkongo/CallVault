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
    fun clean() = BoundedCall.forgetForTest()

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

    @Test
    fun `a second handshake while one is hung is not started`() {
        // A handshake stuck in a socket read ignores the interrupt: it keeps its slot after the caller gave up.
        val release = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            assertEquals(
                PairingRun.Result.TimedOut,
                PairingRun.run(50) { while (!release.get()) { try { Thread.sleep(5) } catch (_: InterruptedException) { } }; true },
            )
            assertEquals(PairingRun.Result.Busy, PairingRun.run(50) { true })
            assertEquals(PairingOutcome.DID_NOT_FINISH, PairingOutcome.of(PairingRun.Result.Busy))
        } finally {
            release.set(true)
        }
    }

    @Test
    fun `a pairing has no failure outcome`() {
        assertNull(PairingOutcome.of(PairingRun.Result.Paired))
    }
}
