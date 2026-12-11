/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.AppCallHandOff.KeepAliveStart
import com.baba.callvault.services.recording.AppCallHandOff.Outcome
import com.baba.callvault.services.recording.VoipArmState.Phase
import com.baba.callvault.services.recording.VoipArmState.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #469: the hand-off proves its receiver within a bounded, stop-aware wait, on a fake clock (no wall-clock assertion). */
class AppCallHandOffTest {

    private var now = 1_000L
    private var keepAliveStarts = 0

    private fun handOff(
        start: KeepAliveStart = KeepAliveStart.ACCEPTED,
        recording: () -> Boolean = { false },
        arm: () -> Snapshot,
        stopped: () -> Boolean = { false },
    ) = AppCallHandOff(
        startKeepAlive = { keepAliveStarts++; start },
        voipRecording = recording,
        arm = arm,
        stopped = stopped,
        clock = { now },
        sleep = { now += it },
    )

    private val cold = Snapshot(registered = false, phase = Phase.IDLE, callDetectedAtMs = 0)

    @Test
    fun `cold process - the keep-alive is started once and the detector arming is the proof`() {
        val armsAt = now + 700
        val outcome = handOff(arm = { if (now >= armsAt) Snapshot(true, Phase.ARMED, armsAt) else cold }).run()
        assertEquals(1, keepAliveStarts)
        assertTrue(outcome is Outcome.Proven)
        assertEquals("armed", (outcome as Outcome.Proven).how)
        assertEquals(700L, outcome.afterMs)
    }

    @Test
    fun `an app-call recording already running is proof at once`() {
        val outcome = handOff(recording = { true }, arm = { cold }).run()
        assertEquals(Outcome.Proven(0, AppCallHandOff.Proof.RECORDING), outcome)
    }

    @Test
    fun `not proven within the bound names a detector that never started`() {
        val began = now
        val outcome = handOff(arm = { cold }).run()
        assertTrue(outcome is Outcome.NotProven)
        assertEquals("the app-call detector did not start", (outcome as Outcome.NotProven).reason)
        assertTrue("bounded by PROOF_WAIT_MS", now - began in AppCallHandOff.PROOF_WAIT_MS until AppCallHandOff.PROOF_WAIT_MS + AppCallHandOff.SLICE_MS + 1)
    }

    @Test
    fun `not proven names a running detector that did not take the call`() {
        val outcome = handOff(arm = { Snapshot(true, Phase.IDLE, 0) }).run()
        assertEquals(Outcome.NotProven(AppCallHandOff.NotProvenWhy.DETECTOR_NOT_TAKING), outcome)
    }

    @Test
    fun `a refused keep-alive start is named`() {
        val outcome = handOff(start = KeepAliveStart.REFUSED, arm = { cold }).run()
        assertEquals(Outcome.NotProven(AppCallHandOff.NotProvenWhy.KEEP_ALIVE_REFUSED), outcome)
    }

    @Test
    fun `a keep-alive start that throws is a refusal, never a crash`() {
        val outcome = AppCallHandOff({ error("boom") }, { false }, { cold }, { false }, { now }, { now += it }).run()
        assertEquals(Outcome.NotProven(AppCallHandOff.NotProvenWhy.KEEP_ALIVE_REFUSED), outcome)
    }

    @Test
    fun `a STOP for the call ends the wait at the next turn`() {
        val stopAt = now + 250
        val outcome = handOff(arm = { cold }, stopped = { now >= stopAt }).run()
        assertTrue(outcome is Outcome.Stopped)
        assertTrue((outcome as Outcome.Stopped).afterMs < 250 + AppCallHandOff.SLICE_MS + 1)
    }

    @Test
    fun `the notice is due only when the user's settings record or offer app calls`() {
        assertTrue(AppCallHandOff.shouldHaveBeenRecorded(recordingAllowed = true, voipEnabled = true, autoStart = true))
        assertTrue(AppCallHandOff.shouldHaveBeenRecorded(recordingAllowed = true, voipEnabled = true, autoStart = false))
        assertFalse(AppCallHandOff.shouldHaveBeenRecorded(recordingAllowed = false, voipEnabled = true, autoStart = true))
        assertFalse(AppCallHandOff.shouldHaveBeenRecorded(recordingAllowed = true, voipEnabled = false, autoStart = true))
    }
}
