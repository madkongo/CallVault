/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.StartSkipFlow.Purpose
import com.baba.callvault.services.recording.StartSkipFlow.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** G03-A §2.3 / §8: the start, confirm and skip-watch state machine. */
class StartSkipFlowTest {

    private var clock = 0L
    private val flow = StartSkipFlow<String>(now = { clock })

    private fun opensCapture(steps: List<Step<String>>) = steps.any { it is Step.Proceed || it is Step.Reverse }

    @Test fun `R1 not a skip candidate proceeds at once`() {
        assertEquals(listOf(Step.Read(Purpose.R1)), flow.begin())
        val steps = flow.onRead("whatsapp", skipPkg = null)
        assertEquals(listOf(Step.Proceed("whatsapp", null, null)), steps)
        assertEquals(StartSkipFlow.Phase.DONE, flow.phase)
    }

    @Test fun `R1 a skip candidate opens nothing and waits for a change or the timer (N2)`() {
        flow.begin()
        val steps = flow.onRead("teams", skipPkg = "com.microsoft.teams")
        assertTrue(steps.toString(), !opensCapture(steps))
        assertEquals(listOf(Step.ScheduleTimer(StartSkipFlow.CONFIRM_DELAY_MS)), steps)
        assertEquals(StartSkipFlow.Phase.CONFIRMING, flow.phase)
    }

    @Test fun `no change - R2 at the timer, same app - skip, nothing ever opened, skip-watch begins`() {
        flow.begin(); flow.onRead("teams", "com.microsoft.teams")
        clock += 1_000
        assertEquals(listOf(Step.Read(Purpose.R2)), flow.onTimer())
        val steps = flow.onRead("teams", "com.microsoft.teams")
        assertTrue(!opensCapture(steps))
        assertEquals(Step.Skip("com.microsoft.teams", "teams", 1_000L, "timer"), steps.first())
        assertTrue(steps.contains(Step.ScheduleHeartbeat(StartSkipFlow.HEARTBEAT_MS)))
        assertEquals(StartSkipFlow.Phase.WATCHING, flow.phase)
    }

    @Test fun `an audio change during the wait runs R2 at once, not at 1000 ms (R3-1), and DISAGREE starts`() {
        flow.begin(); flow.onRead("teams", "com.microsoft.teams")
        clock += 40
        assertEquals(listOf(Step.CancelTimer, Step.Read(Purpose.R2)), flow.onAudioChange())
        clock += 5
        assertEquals(listOf(Step.Proceed("devyce", 45L, "change")), flow.onRead("devyce", null))
    }

    @Test fun `a change while R1 is in flight is coalesced into one R2 the moment R1 returns`() {
        flow.begin()
        assertEquals(emptyList<Step<String>>(), flow.onAudioChange())
        assertEquals(emptyList<Step<String>>(), flow.onAudioChange())
        assertEquals(listOf(Step.Read(Purpose.R2)), flow.onRead("teams", "com.microsoft.teams"))
    }

    @Test fun `R2 a skip candidate for another app is not a confirmation`() {
        flow.begin(); flow.onRead("teams", "com.microsoft.teams"); flow.onTimer()
        assertTrue(opensCapture(flow.onRead("other", "com.other.excluded")))
    }

    @Test fun `the timer after the change already ran R2 does nothing`() {
        flow.begin(); flow.onRead("teams", "com.microsoft.teams"); flow.onAudioChange()
        assertEquals(emptyList<Step<String>>(), flow.onTimer())
    }

    @Test fun `skip-watch reads the first change at once and coalesces a second change during the read`() {
        skipConfirmed()
        assertEquals(listOf(Step.Read(Purpose.WATCH)), flow.onAudioChange())
        assertEquals(emptyList<Step<String>>(), flow.onAudioChange())   // in flight: remembered, no second read yet
        assertEquals(listOf(Step.Read(Purpose.WATCH)), flow.onRead("teams", "com.microsoft.teams"))   // one immediate re-read
        assertEquals(emptyList<Step<String>>(), flow.onRead("teams", "com.microsoft.teams"))
        assertEquals(StartSkipFlow.Phase.WATCHING, flow.phase)
    }

    @Test fun `a skip-watch read that is not the same skip reverses, and the watch stops`() {
        skipConfirmed()
        flow.onAudioChange()
        val steps = flow.onRead("devyce", null)
        assertEquals(listOf(Step.CancelHeartbeat, Step.Reverse("devyce")), steps)
        assertEquals(StartSkipFlow.Phase.DONE, flow.phase)
        assertEquals(emptyList<Step<String>>(), flow.onAudioChange())
    }

    @Test fun `the heartbeat re-reads and re-arms`() {
        skipConfirmed()
        assertEquals(listOf(Step.Read(Purpose.WATCH)), flow.onHeartbeat())
        assertEquals(listOf(Step.ScheduleHeartbeat(StartSkipFlow.HEARTBEAT_MS)), flow.onRead("teams", "com.microsoft.teams"))
    }

    private fun skipConfirmed() {
        flow.begin(); flow.onRead("teams", "com.microsoft.teams"); flow.onTimer(); flow.onRead("teams", "com.microsoft.teams")
    }
}
