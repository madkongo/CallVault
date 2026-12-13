/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.voip.VoipCallApps.Standing
import com.baba.callvault.services.recording.CallCandidatesAnswer.Holder
import com.baba.callvault.services.recording.CallCandidatesAnswer.Holders
import com.baba.callvault.services.recording.VoipRecorderCheck.Cal
import com.baba.callvault.services.recording.VoipRecorderCheck.Decision
import com.baba.callvault.services.recording.VoipRecorderCheck.Source
import com.baba.callvault.services.recording.VoipRecorderCheck.Why
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipJudgeLines
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BabApps #579 commit 7 (design D17; T-34 app unit, T-38, T-40, addendum r7a L1): the recorder check skips a dump only when it is ON for
 * every source on this binder, no app holder is a proven calling app and the count check is not contradicted; a dump that disagrees with
 * the holder set, twice in a row, turns the binder OFF.
 */
class VoipRecorderCheckTest {

    private val lines = mutableListOf<SafeLine>()
    private val check = VoipRecorderCheck { lines += it }
    private val vc = setOf(Source.VOICE_COMMUNICATION)
    private val none = { _: Holder -> Standing.NONE }

    private fun holders(answer: String) = CallCandidatesAnswer.parse("v1;cap=-;play=-;mode=not-read;tel=-;filtered=0;ms=3;$answer").judge.rec
    private fun rec(uid: Int, pkg: String?, source: String) = VoipNormalModePolicy.Recorder(uid, pkg, source)
    private fun decide(slot: String, holders: Holders, sources: Set<Source>? = vc, tap: Boolean = false, marks: Boolean = true, standing: (Holder) -> Standing = none) =
        check.decide(slot, sources, holders, tap, marks, standing)

    /** Binder [slot]'s VC source agrees once: app 10500 records and holds the op. */
    private fun agree(slot: String) = check.afterDump(slot, listOf(rec(10_500, "com.x", "VOICE_COMMUNICATION")), holders("rec=10500:com.x")) { error("no confirm") }

    @Test
    fun `an uncalibrated binder dumps, and an agreeing dump turns on that source of that binder only`() {
        assertEquals(Decision.Dump(Why.NOT_ON), decide("A", holders("rec=10500:com.x")))
        agree("A")
        assertEquals(Cal.ON, check.state("A", Source.VOICE_COMMUNICATION))
        assertEquals(Cal.UNCALIBRATED, check.state("A", Source.MIC))
        assertEquals(Cal.UNCALIBRATED, check.state("B", Source.VOICE_COMMUNICATION))
        assertEquals(Decision.NoCall, decide("A", holders("rec=10500:com.x")))
        assertEquals(Decision.Dump(Why.NOT_ON), decide("B", holders("rec=10500:com.x")))
    }

    @Test
    fun `a recorder missing from the holders and missing again on the confirming read turns the binder off, said once`() {
        agree("A")
        var confirms = 0
        repeat(2) {
            check.afterDump("A", listOf(rec(10_600, "com.y", "VOICE_COMMUNICATION")), holders("rec=10500:com.x")) { confirms++; holders("rec=10500:com.x") }
        }
        assertEquals(1, confirms)
        assertEquals(Cal.OFF, check.state("A", Source.VOICE_COMMUNICATION))
        assertEquals(Cal.OFF, check.state("A", Source.MIC))
        assertEquals(Decision.Dump(Why.NOT_ON), decide("A", holders("rec=10500:com.x")))
        assertEquals(1, lines.count { it.template == VoipJudgeLines.DET_REC_CHECK_OFF })
        assertEquals(Cal.UNCALIBRATED, check.state("B", Source.VOICE_COMMUNICATION))
    }

    @Test
    fun `a recorder that is there on the confirming read started between the reads, so the check stays on`() {
        agree("A")
        check.afterDump("A", listOf(rec(10_600, "com.y", "VOICE_COMMUNICATION")), holders("rec=10500:com.x")) { holders("rec=10500:com.x,10600:com.y") }
        assertEquals(Cal.ON, check.state("A", Source.VOICE_COMMUNICATION))
        assertEquals(0, lines.size)
    }

    @Test
    fun `an unread or absent holder set always dumps, and never turns anything on or off`() {
        agree("A")
        assertEquals(Decision.Dump(Why.REC_UNREAD), decide("A", holders("rec=unread")))
        assertEquals(Decision.Dump(Why.OLD_HOST), decide("A", CallCandidatesAnswer.parse("v1;cap=-;play=-;mode=not-read;tel=-;filtered=0;ms=3").judge.rec))
        check.afterDump("A", listOf(rec(10_600, "com.y", "VOICE_COMMUNICATION")), holders("rec=unread")) { error("no confirm") }
        assertEquals(Cal.ON, check.state("A", Source.VOICE_COMMUNICATION))
    }

    @Test
    fun `a source with no state, or one the check does not know, dumps`() {
        agree("A")
        assertEquals(Decision.Dump(Why.NOT_ON), decide("A", holders("rec=10500:com.x"), sources = setOf(Source.VOICE_COMMUNICATION, Source.MIC)))
        assertEquals(setOf(Source.VOICE_COMMUNICATION), VoipRecorderCheck.sourcesOf("p=12;r=44/7"))
        assertEquals(null, VoipRecorderCheck.sourcesOf("p=12;r=44/7,45/1999"))
        assertEquals(Decision.Dump(Why.NO_SOURCE), decide("A", holders("rec=10500:com.x"), sources = VoipRecorderCheck.sourcesOf("p=12;r=45/1999")))
    }

    @Test
    fun `a voice-communication recording with no app holder is a contradiction, and the host or a platform uid is no holder`() {
        agree("A")
        assertEquals(Decision.Dump(Why.CONTRADICTED), decide("A", holders("rec=-")))
        assertEquals(Decision.Dump(Why.CONTRADICTED), decide("A", holders("rec=2000:com.android.shell")))
    }

    @Test
    fun `the count check is for voice-communication recordings only`() {
        check.afterDump("A", listOf(rec(10_500, "com.x", "MIC")), holders("rec=10500:com.x")) { error("no confirm") }
        assertEquals(Decision.NoCall, decide("A", holders("rec=-"), sources = setOf(Source.MIC)))
    }

    @Test
    fun `a platform-uid call-voice recording holds no op, so it is remembered for the binder and left out of the count check`() {
        agree("A")
        check.afterDump("A", listOf(rec(1_041, null, "VOICE_COMMUNICATION")), holders("rec=-")) { error("no confirm for a platform uid") }
        assertEquals(Cal.ON, check.state("A", Source.VOICE_COMMUNICATION))
        assertEquals(Decision.NoCall, decide("A", holders("rec=-")))
        assertEquals(Decision.Dump(Why.CONTRADICTED), decide("B", holders("rec=-")))
    }

    @Test
    fun `a holder whose uid has a marked package is a proven holder, whichever package AppOps named`() {
        agree("A")
        val packagesFor = { uid: Int -> if (uid == 10_700) listOf("com.p1", "com.p2") else emptyList() }
        val marked = { pkg: String -> if (pkg == "com.p1") Standing.UNGATED else Standing.NONE }
        val standing = { h: Holder -> VoipRecorderCheck.standingOverUid(h, packagesFor, marked) }
        assertEquals(Standing.UNGATED, standing(Holder(10_700, "com.p2")))
        assertEquals(Decision.Dump(Why.PROVEN_HOLDER), decide("A", holders("rec=10700:com.p2"), standing = standing))
    }

    @Test
    fun `a held Record tap and a failed marks read always dump`() {
        agree("A")
        assertEquals(Decision.Dump(Why.TAP_HELD), decide("A", holders("rec=10500:com.x"), tap = true))
        assertEquals(Decision.Dump(Why.MARKS_UNREAD), decide("A", holders("rec=10500:com.x"), marks = false))
    }

    @Test
    fun `a host that pushed and now polls is said once, and a host that always polled is not`() {
        check.noteSource("A", CallCandidatesAnswer.RecSource.POLL)
        check.noteSource("B", CallCandidatesAnswer.RecSource.PUSH)
        check.noteSource("B", CallCandidatesAnswer.RecSource.POLL)
        check.noteSource("B", CallCandidatesAnswer.RecSource.POLL)
        assertEquals(1, lines.count { it.template == VoipJudgeLines.DET_REC_CHECK_PUSH_DRIFT })
    }
}
