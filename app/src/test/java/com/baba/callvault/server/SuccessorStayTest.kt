/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.DeliveryResult.ACCEPTED
import com.baba.callvault.server.DeliveryResult.REFUSED_OR_HELD
import com.baba.callvault.server.DeliveryResult.TRANSPORT_FAILED
import com.baba.callvault.server.SuccessorStay.Why
import org.junit.Assert.assertEquals
import org.junit.Test

class SuccessorStayTest {

    private fun stay(
        result: DeliveryResult = TRANSPORT_FAILED, ho: Boolean = true, stale: Int? = 50, p0: Int = 50,
        reparented: Boolean = true, others: Int? = 0, counter: IntArray = IntArray(2),
    ) = SuccessorStay.decide(result, ho, stale, p0, { counter[0]++; reparented }, { counter[1]++; others })

    @Test fun `all four conditions hold - it stays`() = assertEquals(Why.STAY, stay())

    @Test fun `each condition false exits`() {
        assertEquals(Why.NOT_TRANSPORT_FAILED, stay(result = ACCEPTED))
        assertEquals(Why.NOT_TRANSPORT_FAILED, stay(result = REFUSED_OR_HELD))
        assertEquals(Why.NOT_A_HANDOVER, stay(ho = false))
        assertEquals(Why.NOT_A_HANDOVER, stay(stale = null))
        assertEquals("setsid forked: the parent is not the stale daemon", Why.PARENT_NOT_STALE, stay(p0 = 51))
        assertEquals("the stale daemon is still there", Why.PARENT_STILL_THERE, stay(reparented = false))
        assertEquals("another host runs", Why.OTHER_HOST_OR_UNKNOWN, stay(others = 1))
    }

    @Test fun `an unknown scan exits, never stays`() = assertEquals(Why.OTHER_HOST_OR_UNKNOWN, stay(others = null))

    @Test fun `a held delivery guard is not a failed transport`() {
        assertEquals(REFUSED_OR_HELD, DeliveryResults.classify(guardAllows = false, replyAccepted = null))
        assertEquals(TRANSPORT_FAILED, DeliveryResults.classify(guardAllows = true, replyAccepted = null))
        assertEquals(ACCEPTED, DeliveryResults.classify(guardAllows = true, replyAccepted = true))
        assertEquals(REFUSED_OR_HELD, DeliveryResults.classify(guardAllows = true, replyAccepted = false))
    }

    @Test fun `the expensive reads run only when everything before them held`() {
        val c = IntArray(2)
        stay(result = ACCEPTED, counter = c); assertEquals(0, c[0] + c[1])
        stay(p0 = 9, counter = c); assertEquals(0, c[0] + c[1])
        stay(reparented = false, counter = c); assertEquals("polled, scan skipped", 1, c[0]); assertEquals(0, c[1])
        stay(counter = c); assertEquals(2, c[0]); assertEquals(1, c[1])
    }
}

class HandoverArrivalBusyTest {
    private val r = HandoverArrivalBusy.Read.values()
    private fun reason(phase: CallPhase.Phase, held: HandoverArrivalBusy.Read, stale: HandoverArrivalBusy.Read) =
        HandoverArrivalBusy.reason(phase, held, stale)

    @Test fun `ringing or none with both idle goes on`() {
        for (p in listOf(CallPhase.Phase.RINGING, CallPhase.Phase.NONE)) {
            assertEquals(null, reason(p, HandoverArrivalBusy.Read.ABSENT, HandoverArrivalBusy.Read.FREE))
            assertEquals(null, reason(p, HandoverArrivalBusy.Read.FREE, HandoverArrivalBusy.Read.FREE))
        }
    }

    @Test fun `an answered call refuses before any busy read is considered`() {
        for (h in r) for (s in r) assertEquals(SuccessorArrival.RefuseWhy.CALL_ANSWERED, reason(CallPhase.Phase.ANSWERED, h, s))
    }

    @Test fun `either binder recording refuses, either unread or foreign reason refuses, never free`() {
        assertEquals(SuccessorArrival.RefuseWhy.RECORDING_RUNNING, reason(CallPhase.Phase.RINGING, HandoverArrivalBusy.Read.RECORDING, HandoverArrivalBusy.Read.FREE))
        assertEquals(SuccessorArrival.RefuseWhy.RECORDING_RUNNING, reason(CallPhase.Phase.RINGING, HandoverArrivalBusy.Read.FREE, HandoverArrivalBusy.Read.RECORDING))
        assertEquals(SuccessorArrival.RefuseWhy.RECORDER_OWN_REASON, reason(CallPhase.Phase.NONE, HandoverArrivalBusy.Read.FREE, HandoverArrivalBusy.Read.UNREAD))
        assertEquals(SuccessorArrival.RefuseWhy.RECORDER_OWN_REASON, reason(CallPhase.Phase.NONE, HandoverArrivalBusy.Read.OTHER_REASON, HandoverArrivalBusy.Read.FREE))
    }

    @Test fun `a dump maps to a read`() {
        assertEquals(HandoverArrivalBusy.Read.UNREAD, HandoverArrivalBusy.readOf(null))
        assertEquals(HandoverArrivalBusy.Read.FREE, HandoverArrivalBusy.readOf(""))
        assertEquals(HandoverArrivalBusy.Read.RECORDING, HandoverArrivalBusy.readOf(RecorderBusy.RECORDING_TEXT))
        assertEquals(HandoverArrivalBusy.Read.OTHER_REASON, HandoverArrivalBusy.readOf("x"))
    }

    @Test fun `after the kill the arrival arms even if the call was answered meanwhile`() {
        // SuccessorArrival.handle asks busy once, before the kill; nothing re-asks between kill and arm (design 2.8 point 3).
        val order = mutableListOf<String>()
        val v = SuccessorArrival.handle("ab".repeat(16), { true }, { order += "busy"; null }, { order += "kill" }, { order += "arm" }, { order += "refuse" })
        assertEquals(SuccessorArrival.Verdict.ACCEPTED, v)
        assertEquals(listOf("busy", "kill", "arm"), order)
    }
}
