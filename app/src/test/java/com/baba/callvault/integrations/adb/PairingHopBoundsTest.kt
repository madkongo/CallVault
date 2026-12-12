/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.recording.PairingProbeGate
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * rf/g04-e2 round 2, general M2: the worst delay a call can suffer from the hop, and how long the listener can wait. Each loopback connect asks the
 * call veto first, the connect lock is released between tries (a try is one bounded `withLockIfFree`), and the hop does not start its second
 * adbd restart late.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PairingHopBoundsTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before fun setUp() { DuringCallsWd.forgetForTest(); mockkObject(AdbShell) }
    @After fun tearDown() { unmockkAll(); DuringCallsWd.forgetForTest() }

    @Test
    fun aLoopbackConnectIsNotStartedWhileACallSignalIsUp() {
        every { AdbShell.pairingConnectLoopbackOnce(any()) } returns true
        val token = DuringCallsWd.signalToken()
        val steps = PairingHopRealSteps(context, token, PairingProbeGate())
        assertTrue("sanity: with no call the connect is asked", steps.connectLoopbackOnce())
        DuringCallsWd.onCallSignal()
        assertFalse("a ring came: no connect", steps.connectLoopbackOnce())
        verify(exactly = 1) { AdbShell.pairingConnectLoopbackOnce(any()) }
    }

    @Test
    fun theLoopbackTryIsOneSecondAtMost() {
        assertEquals(1_000L, AdbShell.PAIRING_LOOPBACK_BUDGET_MS)
    }

    @Test
    fun aHopThatWasSlowBeforeTheFireIsNotFiredLateBecauseItWouldRunPastTheWakelock() {
        val clock = MemClock()
        val steps = ScriptSteps(clock).apply { nowMs = PairingHop.HOP_BUDGET_MS + 1 }
        val out = runBlocking { PairingHop.run(PairingHop.Via.CALL_END, PairingRead.Found(100L), steps, clock) }
        assertEquals(PairingHop.Outcome.Cancelled(PairingHop.Stage.BUDGET), out)
        assertFalse(steps.calls.contains("fire"))
        assertTrue("the whole worst case fits the wakelock", PairingHop.HOP_BUDGET_MS + PairingHop.POST_FIRE_WORST_MS <= PairingWake.WAKELOCK_MS)
    }

    @Test
    fun aCallThatRingsAfterTheFireStopsEveryLaterConnectAndTheSecondRestart() {
        val clock = MemClock()
        val steps = object : ScriptSteps(clock) {
            override fun fireTcpip(): FireResult { vetoed = true; return super.fireTcpip() } // the ring lands during the fire
        }
        runBlocking { PairingHop.run(PairingHop.Via.CALL_END, PairingRead.Found(100L), steps, clock) }
        assertEquals("no connect after the veto", 0, steps.calls.count { it == "connect" })
        assertEquals("the close is asked once and a vetoed close is not retried", 1, steps.calls.count { it == "close" })
    }

    @Test
    fun theWorstCallDelayFromTheHopIsStatedAndUnderEleven() {
        assertTrue("fire + one in-flight connect + the ping + the recorder's own bring-up", PairingHop.WORST_CALL_DELAY_MS <= 11_000L)
    }
}
