/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.CallCandidatesAnswer.Epoch
import com.baba.callvault.services.recording.CallCandidatesAnswer.Gate
import com.baba.callvault.services.recording.CallCandidatesAnswer.Holder
import com.baba.callvault.services.recording.CallCandidatesAnswer.Holders
import com.baba.callvault.services.recording.CallCandidatesAnswer.Managed
import com.baba.callvault.services.recording.CallCandidatesAnswer.Pkgs
import com.baba.callvault.services.recording.CallCandidatesAnswer.RecSource
import com.baba.callvault.services.recording.CallCandidatesAnswer.Seen
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BabApps #579 commit 5 (design D23, addendum r7a): the app reads every `voipJudgeRead` field. Absent = an old host; an unknown word = UNREAD;
 * a list with one unreadable item = UNREAD; the fields every other caller reads parse exactly as before.
 */
class CallCandidatesJudgeFieldsTest {

    private val base = "v1;cap=10100:VC:false;play=10100;mode=not-read;tel=com.a;filtered=0;ms=12"

    private fun judge(answer: String) = CallCandidatesAnswer.parse(answer).judge

    @Test
    fun `a full judge answer reads every field`() {
        val j = judge("$base;tgate=in;tongoing=com.a,com.android.phone;tself=com.a;tmanaged=0;rec=10100:com.a,10200:com.b;recsrc=push;aepoch=5eed:3")
        assertEquals(Gate.IN, j.gate)
        assertEquals(Pkgs(Seen.READ, listOf("com.a", "com.android.phone")), j.ongoing)
        assertEquals(Pkgs(Seen.READ, listOf("com.a")), j.self)
        assertEquals(Managed.NO, j.managed)
        assertEquals(Holders(Seen.READ, listOf(Holder(10_100, "com.a"), Holder(10_200, "com.b"))), j.rec)
        assertEquals(RecSource.PUSH, j.recSource)
        assertEquals(Epoch(Seen.READ, "5eed", 3), j.epoch)
    }

    @Test
    fun `the none words read as empty or not read, and an unlinked epoch has no death count`() {
        val j = judge("$base;tgate=none;tongoing=-;tself=-;tmanaged=-;rec=-;recsrc=poll;aepoch=5eed:unlinked")
        assertEquals(Gate.NONE, j.gate)
        assertEquals(Pkgs(Seen.EMPTY), j.ongoing)
        assertEquals(Pkgs(Seen.EMPTY), j.self)
        assertEquals(Managed.NOT_READ, j.managed)
        assertEquals(Holders(Seen.EMPTY), j.rec)
        assertEquals(RecSource.POLL, j.recSource)
        assertEquals(Epoch(Seen.READ, "5eed", null), j.epoch)
    }

    @Test
    fun `an old host's answer has none of the fields, which is ABSENT and not unread`() {
        val j = judge(base)
        assertEquals(Gate.ABSENT, j.gate)
        assertEquals(Seen.ABSENT, j.ongoing.seen)
        assertEquals(Seen.ABSENT, j.self.seen)
        assertEquals(Managed.ABSENT, j.managed)
        assertEquals(Seen.ABSENT, j.rec.seen)
        assertEquals(RecSource.ABSENT, j.recSource)
        assertEquals(Seen.ABSENT, j.epoch.seen)
    }

    @Test
    fun `a word this app does not know is unread`() {
        val j = judge("$base;tgate=maybe;tongoing=unread;tself=unread;tmanaged=2;rec=unread;recsrc=stream;aepoch=xyz")
        assertEquals(Gate.UNREAD, j.gate)
        assertEquals(Seen.UNREAD, j.ongoing.seen)
        assertEquals(Seen.UNREAD, j.self.seen)
        assertEquals(Managed.UNREAD, j.managed)
        assertEquals(Seen.UNREAD, j.rec.seen)
        assertEquals(RecSource.UNREAD, j.recSource)
        assertEquals(Seen.UNREAD, j.epoch.seen)
    }

    @Test
    fun `one item that does not read makes the whole list unread, never a shorter list`() {
        val j = judge("$base;tongoing=com.a,;tself=com.a,1bad;rec=10100:com.a,oops")
        assertEquals(Pkgs(Seen.UNREAD), j.ongoing)
        assertEquals(Pkgs(Seen.UNREAD), j.self)
        assertEquals(Holders(Seen.UNREAD), j.rec)
    }

    @Test
    fun `the fields the identity reader and the hold probe read parse exactly as at base`() {
        val withJudge = CallCandidatesAnswer.parse("$base;tgate=unread;tongoing=com.a;tself=com.a;tmanaged=-;rec=10100:com.a;recsrc=poll;aepoch=5eed:0")
        val without = CallCandidatesAnswer.parse("$base;tgate=unread")
        assertEquals(without.copy(judge = withJudge.judge), withJudge)
        assertEquals(true, withJudge.telGateUnread)
        assertEquals(CallCandidatesAnswer.State.READ, withJudge.telState)
        assertEquals(listOf("com.a"), withJudge.telPackages)
    }

    @Test
    fun `a reply that is not a v1 answer is unread in every judge field`() {
        val j = judge(null.toString())
        assertEquals(Gate.UNREAD, j.gate)
        assertEquals(Seen.UNREAD, j.rec.seen)
        assertEquals(Seen.UNREAD, j.epoch.seen)
    }
}
