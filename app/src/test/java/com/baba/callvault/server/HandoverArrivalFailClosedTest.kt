/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.server.HandoverArrivalBusy.Read
import com.baba.callvault.server.SuccessorArrival.RefuseWhy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G04-D2 r2 general M2 (a busy read that throws is ANSWERED) and L1 (the phase is read again right before the kill). */
class HandoverArrivalFailClosedTest {

    @Test fun `a hand-over arrival whose busy read throws is refused as call answered, never killed or armed`() {
        var killed = false
        var armed = false
        var refusedWith: RefuseWhy? = null
        val verdict = SuccessorArrival.handle(
            nonce = "ab".repeat(16), consume = { true }, busyReason = { error("an OEM quirk") },
            killOthers = { killed = true }, arm = { armed = true }, refuse = { refusedWith = it },
            onBusyThrow = RefuseWhy.CALL_ANSWERED,
        )
        assertEquals(SuccessorArrival.Verdict.REFUSED_BUSY, verdict)
        assertEquals(RefuseWhy.CALL_ANSWERED, refusedWith)
        assertFalse("the old recorder was never killed", killed)
        assertFalse(armed)
    }

    @Test fun `a mic-heal arrival keeps today's reading of a throwing busy read`() {
        var armed = false
        val verdict = SuccessorArrival.handle(
            nonce = "ab".repeat(16), consume = { true }, busyReason = { error("x") }, killOthers = {}, arm = { armed = true }, refuse = {},
        )
        assertEquals(SuccessorArrival.Verdict.ACCEPTED, verdict)
        assertTrue(armed)
    }

    @Test fun `the phase is read again after the busy reads, an answer in between refuses`() {
        val phases = ArrayDeque(listOf(CallPhase.Phase.RINGING, CallPhase.Phase.ANSWERED))
        val why = HandoverArrivalBusy.reasonRechecked({ phases.removeFirst() }, { Read.FREE }, { Read.FREE })
        assertEquals(RefuseWhy.CALL_ANSWERED, why)
    }

    @Test fun `an answered phase on the first read stops before any busy read`() {
        var reads = 0
        val why = HandoverArrivalBusy.reasonRechecked({ CallPhase.Phase.ANSWERED }, { reads++; Read.FREE }, { reads++; Read.FREE })
        assertEquals(RefuseWhy.CALL_ANSWERED, why)
        assertEquals(0, reads)
    }

    @Test fun `ringing both times and both free runs, a recording or an unread binder refuses`() {
        assertNull(HandoverArrivalBusy.reasonRechecked({ CallPhase.Phase.RINGING }, { Read.FREE }, { Read.ABSENT }))
        assertEquals(RefuseWhy.RECORDING_RUNNING, HandoverArrivalBusy.reasonRechecked({ CallPhase.Phase.NONE }, { Read.RECORDING }, { Read.FREE }))
        assertEquals(RefuseWhy.RECORDER_OWN_REASON, HandoverArrivalBusy.reasonRechecked({ CallPhase.Phase.NONE }, { Read.FREE }, { Read.UNREAD }))
    }

    @Test fun `the provider passes the fail-closed reason for a hand-over and uses the rechecked reading`() {
        val text = listOf("app/src/main/java/com/baba/callvault/server/RecorderBinderProvider.kt", "src/main/java/com/baba/callvault/server/RecorderBinderProvider.kt")
            .map { File(it) }.first { it.exists() }.readText()
        assertTrue(text.contains("onBusyThrow = if (isHandover) SuccessorArrival.RefuseWhy.CALL_ANSWERED else null"))
        assertTrue(text.contains("HandoverArrivalBusy.reasonRechecked("))
    }
}
