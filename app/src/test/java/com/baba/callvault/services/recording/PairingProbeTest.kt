/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingProbeTest {
    @Test
    fun `a probe cancelled before it starts never connects`() {
        var connects = 0
        val r = PairingProbe.run(isCancelled = { true }, connect = { connects++; true }, onConnected = {})
        assertEquals(PairingProbe.Result.CANCELLED_BEFORE_CONNECT, r)
        assertEquals(0, connects)
    }

    @Test
    fun `a probe cancelled during its connect stops without recording anything`() {
        var cancelled = false
        var recorded = false
        val r = PairingProbe.run(isCancelled = { cancelled }, connect = { cancelled = true; true }, onConnected = { recorded = true })
        assertEquals(PairingProbe.Result.CANCELLED_AFTER_CONNECT, r)
        assertFalse(recorded)
    }

    @Test
    fun `a probe that connects records it, a refused one does not, a busy lock is not waited for`() {
        var recorded = 0
        assertEquals(PairingProbe.Result.CONNECTED, PairingProbe.run({ false }, { true }, { recorded++ }))
        assertEquals(1, recorded)
        assertEquals(PairingProbe.Result.REFUSED, PairingProbe.run({ false }, { false }, { recorded++ }))
        assertEquals(PairingProbe.Result.BUSY, PairingProbe.run({ false }, { null }, { recorded++ }))
        assertEquals(1, recorded)
    }

    @Test
    fun `a probe is bounded to a few seconds`() {
        assertTrue("a whole probe fits in 5 s", PairingProbe.MAX_RUN_MS <= 5_000L)
    }

    @Test
    fun `a second probe cannot start while one runs`() {
        val gate = PairingProbeGate()
        assertTrue(gate.tryStart())
        assertFalse(gate.tryStart())
        gate.finish()
        assertTrue(gate.tryStart())
    }

    @Test
    fun `a call's bring-up cancels a running probe and waits for it to finish`() {
        val gate = PairingProbeGate()
        assertTrue(gate.tryStart())
        val pool = Executors.newSingleThreadExecutor()
        try {
            val seen = CountDownLatch(1)
            pool.submit { while (!gate.isCancelled()) Thread.sleep(5); seen.countDown(); Thread.sleep(50); gate.finish() }
            assertTrue("no probe left after the wait", gate.cancelAndAwait(5_000))
            assertTrue("the probe saw the cancel", seen.await(1, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `waiting for a probe that never finishes is bounded`() {
        val gate = PairingProbeGate()
        assertTrue(gate.tryStart())
        val t0 = System.currentTimeMillis()
        assertFalse(gate.cancelAndAwait(150))
        assertTrue(System.currentTimeMillis() - t0 < 2_000)
    }

    @Test
    fun `with no probe running the wait returns at once`() {
        assertTrue(PairingProbeGate().cancelAndAwait(5_000))
    }

    @Test
    fun `a new probe starts un-cancelled`() {
        val gate = PairingProbeGate()
        gate.tryStart(); gate.cancelAndAwait(10); gate.finish()
        assertTrue(gate.tryStart())
        assertFalse(gate.isCancelled())
    }
}
