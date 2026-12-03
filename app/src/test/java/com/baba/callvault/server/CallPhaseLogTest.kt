/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.SideloadHandoverPolicy.Decision
import com.baba.callvault.server.SideloadHandoverRunner.Event
import com.baba.callvault.system.diagnostics.HandoverLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** G04-D2 fix r1: the log says WHICH signal decided the phase, with every input (the emulator smoke could not tell). */
class CallPhaseLogTest {
    private val ring = CallPhase.Signals(
        phonePermissionGranted = true, telephony = CallPhase.TelephonyRead.RINGING, telecomInCall = true, audio = CallPhase.AudioRead.NORMAL,
        voipRecording = false, managedCall = true, appRinging = false, appAnsweredFresh = false,
    )

    @Test fun `a phase line names the phase, the basis and every input`() {
        val text = HandoverLog.phaseLine(ring, CallPhase.read(ring)).render()
        assertTrue(text, text.startsWith("sideload hand-over: call phase RINGING by RING_SIGNAL"))
        for (part in listOf("permission=true", "telephony=RINGING", "telecom=YES", "managed=YES", "audio=NORMAL", "voipRec=false",
            "appRing=false", "appAnswered=false", "appHeld=false", "liveRec=false", "offhookSeen=false", "voiceCommPlayback=false")) {
            assertTrue("$part in $text", text.contains(part))
        }
    }

    @Test fun `an unreadable input is told as UNREAD, not as false`() {
        val s = ring.copy(telecomInCall = null, managedCall = null)
        val text = HandoverLog.phaseLine(s, CallPhase.read(s)).render()
        assertTrue(text, text.contains("telecom=UNREAD") && text.contains("managed=UNREAD"))
    }

    @Test fun `the skip line carries the basis of the answered read`() {
        val answered = ring.copy(telephony = CallPhase.TelephonyRead.OFFHOOK)
        val text = HandoverLog.lineOf(Event.Skip(Decision.ANSWERED, CallPhase.read(answered))).render()
        assertEquals("sideload hand-over: skipped, ANSWERED; the call phase was read as ANSWERED by ANSWER_SIGNAL", text)
    }

    @Test fun `a skip with no reading keeps the plain line`() {
        assertEquals("sideload hand-over: skipped, ANSWERED", HandoverLog.lineOf(Event.Skip(Decision.ANSWERED)).render())
    }

    @Test fun `the runner hands the last phase reading to its skip event`() {
        val events = mutableListOf<Event>()
        val reading = CallPhase.Reading(CallPhase.Phase.ANSWERED, CallPhase.Basis.UNREADABLE)
        val deps = object : SideloadHandoverRunner.Deps {
            override fun snapshot() = SideloadHandoverRunner.Snapshot(true, false, false, true, "/new/base.apk", "/old/base.apk", false, 10, 5L)
            override fun loadTries(stalePid: Int, staleStartTicks: Long) = SideloadHandoverPolicy.Tries.none(10, 5L, 1)
            override fun saveTries(t: SideloadHandoverPolicy.Tries) {}
            override fun phase() = CallPhase.Phase.ANSWERED
            override fun lastPhaseReading() = reading
            override fun staleBusy() = false
            override fun newNonce() = "ab".repeat(16)
            override fun ask(installedApk: String, nonce: String) = SideloadHandoverRunner.Answer.NoAnswer
            override fun successorArrived() = false
            override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean) = false
            override fun nowElapsed() = 1_000_000L
            override fun writeMark(stage: SideloadHandoverRunner.Stage) {}
            override fun log(event: Event) { events += event }
        }
        SideloadHandoverRunner(deps).runOnce()
        assertTrue(events.toString(), events.contains(Event.Skip(Decision.ANSWERED, reading)))
    }
}
