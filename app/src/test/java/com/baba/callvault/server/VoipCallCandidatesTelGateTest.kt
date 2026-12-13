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
import com.baba.callvault.services.recording.CallCandidatesAnswer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #579 round 4, D1: the normal-mode judge's Telecom read in the host. `dumpsys telecom` runs only when Telecom's cheap `isInCall`
 * says a call is up (AOSP 11 to 17 count self-managed calls there), or cannot be read; a dump is reused for 10 s.
 */
class VoipCallCandidatesTelGateTest {

    private val host = 2000
    private val liveCall = "  mCalls:\n    [Call id=TC@1, state=ACTIVE, tpac=ComponentInfo{com.example.calls/x}, 1, UserHandle{0}]\n"

    /** Counts the gate and the dumps; [gate] null = unreadable. */
    private class GateReads(var gate: Boolean?, var telecom: String?) : VoipCallCandidates.Reads {
        var now = 0L
        var gateCalls = 0
        var telecomDumps = 0
        override fun reflect(capMs: Long): Reflected = Reflected(emptyList(), emptyList(), null)
        override fun audioDump(capMs: Long): String? = null
        override fun telecomDump(capMs: Long): String? { telecomDumps++; return telecom }
        override fun telecomInCall(capMs: Long): Boolean? { gateCalls++; return gate }
        override fun nowMs(): Long = now
    }

    private fun field(answer: String, key: String): String? =
        answer.split(';').firstOrNull { it.startsWith("$key=") }?.substringAfter('=')

    private fun judgeRead(r: GateReads, cache: VoipCallCandidates.TelecomCache? = VoipCallCandidates.TelecomCache()) =
        VoipCallCandidates.collect(emptySet(), true, host, r, telecomCache = cache)

    @Test
    fun `gate false, no call of any kind is up, so Telecom is empty with no dump`() {
        val r = GateReads(gate = false, telecom = liveCall)
        val a = judgeRead(r)
        assertEquals("empty", field(a, "tel"))
        assertEquals("none", field(a, "tgate"))
        assertEquals(0, r.telecomDumps)
        assertEquals(1, r.gateCalls)
        assertEquals(CallCandidatesAnswer.State.EMPTY, CallCandidatesAnswer.parse(a).telState)
    }

    @Test
    fun `gate true reads the dump, and a later judge within 10 s reuses it, after 10 s it reads again`() {
        val r = GateReads(gate = true, telecom = liveCall)
        val cache = VoipCallCandidates.TelecomCache()
        assertEquals("com.example.calls", field(judgeRead(r, cache), "tel"))
        r.now = 9_999L
        assertEquals("com.example.calls", field(judgeRead(r, cache), "tel"))
        assertEquals("one dump within 10 s", 1, r.telecomDumps)
        r.now = 10_000L
        judgeRead(r, cache)
        assertEquals(2, r.telecomDumps)
        assertEquals("in", field(judgeRead(r, cache), "tgate"))
    }

    @Test
    fun `gate unreadable reads the dump and says so, and the app reads the flag`() {
        val r = GateReads(gate = null, telecom = liveCall)
        val a = judgeRead(r)
        assertEquals(1, r.telecomDumps)
        assertEquals("unread", field(a, "tgate"))
        assertTrue(CallCandidatesAnswer.parse(a).telGateUnread)
        assertFalse(CallCandidatesAnswer.parse(judgeRead(GateReads(gate = true, telecom = liveCall))).telGateUnread)
    }

    @Test
    fun `an unread dump is not cached, so the next judge asks again`() {
        val r = GateReads(gate = true, telecom = null)
        val cache = VoipCallCandidates.TelecomCache()
        judgeRead(r, cache)
        r.telecom = liveCall
        r.now = 1_000L
        assertEquals("com.example.calls", field(judgeRead(r, cache), "tel"))
        assertEquals(2, r.telecomDumps)
    }

    @Test
    fun `a gate that reads false answers empty at once, whatever call the cache still holds`() {
        val r = GateReads(gate = true, telecom = liveCall)
        val cache = VoipCallCandidates.TelecomCache()
        assertEquals("com.example.calls", field(judgeRead(r, cache), "tel"))
        r.gate = false
        r.now = 1_000L
        assertEquals("the call ended: the cached call is not served", "empty", field(judgeRead(r, cache), "tel"))
        assertEquals(1, r.telecomDumps)
    }

    @Test
    fun `the call-start identity read is not gated and never served from the cache`() {
        val r = GateReads(gate = false, telecom = liveCall)
        val cache = VoipCallCandidates.TelecomCache()
        val excluded = VoipCallCandidates.collect(setOf(10500), false, host,
            object : VoipCallCandidates.Reads by r {
                override fun reflect(capMs: Long) = Reflected(listOf(RawCap(10500, VoipCallCandidates.SOURCE_VOICE_COMMUNICATION, false)), listOf(10500), 10500)
            }, telecomCache = cache)
        assertEquals("com.example.calls", field(excluded, "tel"))
        assertEquals(null, field(excluded, "tgate"))
        assertEquals(0, r.gateCalls)
    }

    @Test
    fun `C3 with the gate up an empty dump is Telecom lagging the call, so it is not cached and the next judge reads again`() {
        val r = GateReads(gate = true, telecom = "  mCalls:\n")
        val cache = VoipCallCandidates.TelecomCache()
        assertEquals("empty", field(judgeRead(r, cache), "tel"))
        r.telecom = liveCall
        r.now = 1_500L
        assertEquals("the call Telecom now has is read, not the cached empty", "com.example.calls", field(judgeRead(r, cache), "tel"))
        assertEquals(2, r.telecomDumps)
    }

    @Test
    fun `C3 an empty answer cached while the gate was unreadable is not served once the gate says a call is up`() {
        val r = GateReads(gate = null, telecom = "  mCalls:\n")
        val cache = VoipCallCandidates.TelecomCache()
        judgeRead(r, cache)
        r.now = 1_000L
        judgeRead(r, cache)
        assertEquals("an unreadable gate may reuse its empty answer", 1, r.telecomDumps)
        r.gate = true
        r.telecom = liveCall
        r.now = 2_000L
        assertEquals("com.example.calls", field(judgeRead(r, cache), "tel"))
        assertEquals(2, r.telecomDumps)
    }
}
