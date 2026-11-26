/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.data.health.UnverifiedReason
import com.baba.callvault.server.CaptureLevels
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BabApps #432, round 2, item 4: an app call is judged by the same verdict from the same kind of facts: the near and far
 * level record the capture sent, the Microphone-access reading, the call app's own mute spells, the connection and the finish.
 * Built through [AppCallVerdict], the one place the coordinator turns an ended app call into facts.
 */
class AppCallVerdictTest {

    private val loud = 3_000

    private fun levels(vararg segs: Triple<Int, Int, Int>): CaptureLevels {
        val b = CaptureLevelTrack.Builder(2)
        for ((tenths, near, far) in segs) repeat(tenths) { b.add(intArrayOf(near, far)) }
        val t = b.build()
        return CaptureLevels(2, t.millis, loud, loud, track = t)
    }

    private fun judge(
        levels: CaptureLevels?, farHeard: Boolean = true, micBlockedAt: List<Long> = emptyList(), mute: List<Span> = emptyList(),
        connection: Connection = Connection.Yes(0L), finish: FinishState = FinishState.FINALISED, daemonDied: Boolean = false, size: Long = 400_000L,
    ): CallOutcome = CallVerdict.judge(
        AppCallVerdict.facts(size, daemonDied, farHeard, AppCallEvidence(levels, mute, micBlockedAt, micReads = micBlockedAt.size, connection = connection, finish = finish)),
    )

    @Test
    fun `an app call with both sides heard and its record is verified`() {
        assertEquals(CallOutcome.Verified, judge(levels(Triple(300, loud, loud))))
    }

    @Test
    fun `a WhatsApp call with Microphone access off and the far side heard is named on the near side`() {
        val l = levels(Triple(100, loud, loud), Triple(300, 0, loud))
        assertEquals(CallOutcome.Failed(FailureReason.PART_SILENT_MIC_OFF), judge(l, micBlockedAt = listOf(40_000L)))
    }

    @Test
    fun `the toggle off for the whole call with the far side heard is the near-side mic-off failure too`() {
        val l = levels(Triple(300, 0, loud))
        assertEquals(CallOutcome.Failed(FailureReason.OWN_SIDE_MIC_OFF), judge(l, micBlockedAt = listOf(30_000L)))
    }

    @Test
    fun `a call whose capture sent no record is never verified`() {
        assertEquals(CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED), judge(null))
    }

    @Test
    fun `a far side that was not heard is one-sided, as before`() {
        assertEquals(CallOutcome.Failed(FailureReason.ONE_SIDED), judge(levels(Triple(300, loud, 0)), farHeard = false))
    }

    @Test
    fun `the call app's own mute for the whole call is not a failure of ours`() {
        assertEquals(CallOutcome.Verified, judge(levels(Triple(300, 0, loud)), mute = listOf(Span(0L, 30_000L))))
    }

    @Test
    fun `a finish that is not known is unverified, a lost recorder and an empty file still fail`() {
        assertEquals(CallOutcome.Unverified(UnverifiedReason.FINISH_UNKNOWN), judge(levels(Triple(300, loud, loud)), finish = FinishState.UNKNOWN))
        assertEquals(CallOutcome.Failed(FailureReason.DAEMON_DIED), judge(levels(Triple(300, loud, loud)), daemonDied = true))
        assertEquals(CallOutcome.Failed(FailureReason.EMPTY_FILE), judge(levels(Triple(300, loud, loud)), size = 0L))
    }

    @Test
    fun `an app call that never connected is not connected`() {
        assertEquals(CallOutcome.NotConnected, judge(levels(Triple(300, 0, 0)), connection = Connection.No, size = 98L))
    }

    @Test
    fun `an app call that lost your side is a lost side, and the call app's mute covering it excuses it`() {
        val l = levels(Triple(300, 0, loud))
        assertEquals(CallOutcome.Failed(FailureReason.SIDE_LOST), judge(l))
        assertEquals(CallOutcome.Verified, judge(l, mute = listOf(Span(0L, 30_000L))))
    }
}
