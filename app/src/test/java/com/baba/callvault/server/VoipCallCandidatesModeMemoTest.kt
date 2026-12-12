/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.VoipCallCandidates.RawCap
import com.baba.callvault.server.VoipCallCandidates.Reflected
import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #545 S1-M3: the mode owner came from a full `dumpsys audio` on every identity read that saw an excluded app; now once per call (same app set, 30 s). */
class VoipCallCandidatesModeMemoTest {
    private val host = 2000
    private val vc = VoipCallCandidates.SOURCE_VOICE_COMMUNICATION
    private val owner = "  mAudioModeOwner: AudioModeInfo: mMode=MODE_IN_COMMUNICATION, mPid=1, mUid=10500\n"

    private class Fake(var reflected: Reflected, var audio: String?) : VoipCallCandidates.Reads {
        var now = 0L; var dumps = 0
        override fun reflect(capMs: Long): Reflected? = reflected
        override fun audioDump(capMs: Long): String? { dumps++; return audio }
        override fun telecomDump(capMs: Long): String? = "  mCalls:\n  mCallAudioManager:\n"
        override fun nowMs(): Long = now
    }

    private fun field(answer: String, key: String) = answer.split(';').first { it.startsWith("$key=") }.substringAfter('=')
    private fun seen(uid: Int) = Reflected(listOf(RawCap(uid, vc, false)), listOf(uid), null)

    @Test fun `six identity reads of one call take one dump and every answer is identical to the uncached one`() {
        val plain = Fake(seen(10500), owner)
        val memo = VoipCallCandidates.ModeMemo()
        val cached = Fake(seen(10500), owner)
        repeat(6) {
            val old = VoipCallCandidates.collect(setOf(10500), false, host, plain).substringBefore(";ms=")
            val new = VoipCallCandidates.collect(setOf(10500), false, host, cached, memo = memo).substringBefore(";ms=")
            assertEquals(old, new)
        }
        assertEquals(6, plain.dumps); assertEquals(1, cached.dumps)
    }

    @Test fun `another app, or 30 s later, reads again`() {
        val memo = VoipCallCandidates.ModeMemo(); val f = Fake(seen(10500), owner)
        VoipCallCandidates.collect(setOf(10500, 10600), false, host, f, memo = memo)
        f.reflected = seen(10600); f.audio = owner.replace("10500", "10600")
        assertEquals("10600", field(VoipCallCandidates.collect(setOf(10500, 10600), false, host, f, memo = memo), "mode"))
        assertEquals(2, f.dumps)
        f.now += VoipCallCandidates.ModeMemo.TTL_MS + 1
        VoipCallCandidates.collect(setOf(10500, 10600), false, host, f, memo = memo)
        assertEquals(3, f.dumps)
    }

    @Test fun `clearing the memo at a call's end makes the next call read afresh`() {
        val memo = VoipCallCandidates.ModeMemo(); val f = Fake(seen(10500), owner)
        VoipCallCandidates.collect(setOf(10500), false, host, f, memo = memo)
        memo.clear()
        VoipCallCandidates.collect(setOf(10500), false, host, f, memo = memo)
        assertEquals(2, f.dumps)
    }

    @Test fun `an unreadable dump is never remembered`() {
        val memo = VoipCallCandidates.ModeMemo(); val f = Fake(seen(10500), null)
        repeat(3) { assertEquals("unread", field(VoipCallCandidates.collect(setOf(10500), false, host, f, memo = memo), "mode")) }
        assertEquals(3, f.dumps)
    }

    @Test fun `an unreadable capture list still takes its own dump and uses the fresh mode`() {
        val memo = VoipCallCandidates.ModeMemo(); val f = Fake(seen(10500), owner)
        VoipCallCandidates.collect(setOf(10500), false, host, f, memo = memo)
        f.reflected = Reflected(null, listOf(10500), null)
        VoipCallCandidates.collect(setOf(10500), false, host, f, memo = memo)
        assertEquals(2, f.dumps)
    }

    @Test fun `no excluded app seen takes no dump, with or without the memo`() {
        val f = Fake(seen(10412), owner)
        VoipCallCandidates.collect(setOf(10500), false, host, f, memo = VoipCallCandidates.ModeMemo())
        assertEquals(0, f.dumps)
    }
}
