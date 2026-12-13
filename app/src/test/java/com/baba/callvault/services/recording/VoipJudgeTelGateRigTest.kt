/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.voip.VoipTelecomDeclared
import com.baba.callvault.server.VoipCallCandidates
import io.mockk.every
import io.mockk.mockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #579 round 4, D1, D2, T-I5 and T-I7 on the real detector: a voice room of an app that declares Telecom is judged through the
 * host's cheap Telecom gate, so a room with no call costs no `dumpsys telecom`; a call that registers with Telecom later starts within the
 * candidate's fast tries; a host that keeps coming back cannot make the dump path run more than the dump floor lets it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipJudgeTelGateRigTest : VoipJudgeRigBase() {

    private val minute = 60_000L
    private val hour = 60 * minute
    private val roomCall = "  mCalls:\n    [Call id=TC@1, state=ACTIVE, tpac=ComponentInfo{$otherApp/x}, 1, UserHandle{0}]\n"

    /** The host's own reads, counted: [gate] is Telecom's `isInCall` (null: unreadable), [telecom] the `dumpsys telecom` text. */
    private inner class HostReads(@Volatile var gate: Boolean?, @Volatile var telecom: String?) : VoipCallCandidates.Reads {
        @Volatile var gateCalls = 0
        @Volatile var telecomDumps = 0
        override fun reflect(capMs: Long) = VoipCallCandidates.Reflected(
            listOf(VoipCallCandidates.RawCap(otherUid, VoipCallCandidates.SOURCE_VOICE_COMMUNICATION, false)), listOf(otherUid), null,
        )
        override fun audioDump(capMs: Long): String? = null
        override fun telecomDump(capMs: Long): String? { telecomDumps++; return telecom }
        override fun telecomInCall(capMs: Long): Boolean? { gateCalls++; return gate }
        override fun nowMs(): Long = now()
    }

    /** A voice room of [otherApp], which declares Telecom: its owners come from the live read, Telecom's word from the host's gated read. */
    /** When each owners read of the room started (simulated time). */
    private val readsAt: MutableList<Long> = java.util.Collections.synchronizedList(ArrayList())

    private fun telecomRoom(reads: HostReads) {
        mockkObject(VoipTelecomDeclared)
        every { VoipTelecomDeclared.declares(any(), otherApp) } returns true
        val service = host(live = { readsAt += now(); otherLive })
        val cache = VoipCallCandidates.TelecomCache()
        every { service.voipCallCandidates(any(), true) } answers { VoipCallCandidates.collect(emptySet(), true, 2_000, reads, telecomCache = cache) }
    }

    private fun flap(durationMs: Long) {
        var t = 0L
        run(durationMs, 100, each = { players(*(if (t % 3_200L < 3_000L) intArrayOf(1) else intArrayOf())); t += 100 })
    }

    @Test
    fun `D1 a voice room with no call of any kind costs no Telecom dump in an hour of a 3200 ms flap, and its gate reads stay under 720`() {
        val reads = HostReads(gate = false, telecom = roomCall)
        telecomRoom(reads)
        startDetector()
        recordings(10)
        flap(hour)
        println("RATE telecom room flap 1 h: gate calls = ${reads.gateCalls}, telecom dumps = ${reads.telecomDumps}, live reads = ${liveCalls.get()}")
        assertEquals("no Telecom dump while no call exists\n${diag()}", 0, reads.telecomDumps)
        assertTrue("C1: the flap is one candidate, its slow timer keeps asking: ${reads.gateCalls}", reads.gateCalls >= 15)
        assertTrue("gate calls ${reads.gateCalls}", reads.gateCalls <= 720)
        assertTrue("live reads ${liveCalls.get()}", liveCalls.get() <= 720)
        assertFalse(diag(), detected())
    }

    @Test
    fun `D2 a real call appearing in that room after an hour starts within the start bound and one gate flip`() {
        val reads = HostReads(gate = false, telecom = roomCall)
        telecomRoom(reads)
        startDetector()
        recordings(10)
        flap(hour)
        assertFalse(diag(), detected())
        reads.gate = true
        players(1, 2); recordings(10, 11)
        val took = run(10_000, stepMs = 100) { detected() }
        assertTrue(diag(), detected())
        val bound = VoipNormalModePolicy.HOLD_MS + 1_500L + VoipNormalModePolicy.JUDGE_RETRY_MS
        assertTrue("started $took ms after the call audio (bound $bound)\n${diag()}", took <= bound)
        assertTrue("the call was read from the dump: ${reads.telecomDumps}", reads.telecomDumps >= 1)
    }

    @Test
    fun `D1 a gate the host cannot read leads to the dump, and the always-on log says so`() {
        val reads = HostReads(gate = null, telecom = "  mCalls:\n")
        telecomRoom(reads)
        startDetector()
        players(1); recordings(10)
        run(30_000, stepMs = 250)
        assertTrue("the dump was read: ${reads.telecomDumps}", reads.telecomDumps >= 1)
        assertTrue("the unread gate is said:\n${log()}", log().contains("whether Telecom has a call could not be read"))
        assertFalse(diag(), detected())
    }

    @Test
    fun `T-I5 a call whose Telecom entry lags its audio by 4 s on an old history starts within five fast tries once Telecom has it`() {
        val reads = HostReads(gate = true, telecom = "  mCalls:\n")
        telecomRoom(reads)
        startDetector()
        VoipJudgeHistory.state = VoipJudgeHistory.state.copy(tries = 50, pacer = VoipNormalModePolicy.SlowPacer(
            VoipNormalModePolicy.LookupKind.values().associateWith { 300_000L }, emptyMap(),
        ))
        val formed = now()
        players(1); recordings(10)
        run(4_000, stepMs = 100)
        reads.telecom = roomCall
        val registered = now()
        run(15_000, stepMs = 100) { detected() }
        assertTrue(diag(), detected())
        val after = now() - registered
        assertTrue("started $after ms after Telecom had the call (formed ${registered - formed} ms before)\n${diag()}",
            after <= VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES * VoipNormalModePolicy.JUDGE_RETRY_MS)
    }

    @Test
    @Config(sdk = [30])
    fun `T-I7 a host that comes back every 2 s with call audio pending costs at most 32 dumps in an hour on the dump path`() {
        host(live = { oldRecorderLive }, dump = { null })
        startDetector()
        players(1); recordings(10)
        var t = 0L
        run(hour, 500, each = { if (t % 2_000L == 0L) VoipJudgePull.hostConnected(); t += 500 })
        println("RATE host back every 2 s, pending sig, SDK 30, 1 h: dumps = ${dumpCalls.get()}, lookups = $lookups")
        assertTrue("dumps ${dumpCalls.get()}\n${diag()}", dumpCalls.get() <= 32)
        assertTrue("it keeps asking: ${dumpCalls.get()}", dumpCalls.get() >= 8)
    }

    /** The detector's clock: when its next judge is due (null: none posted). */
    private fun dueAt(): Long? {
        val f = VoipCallDetector::class.java.getDeclaredField("judgeClock").apply { isAccessible = true }
        return (f.get(detector) as VoipJudgeClock).dueAtOrNull()
    }

    @Test
    fun `C1 the same audio back within 10 s is the same candidate, its next judge stays when it was due, with no new start bound`() {
        telecomRoom(HostReads(gate = false, telecom = roomCall))
        startDetector()
        players(1); recordings(10)
        run(60_000, stepMs = 250)
        // The parked judge must fall due inside the window below (1 s gap + 3.5 s + 10 s): stop while it is 5 to 8 s away, not merely >= 6 s
        // (the slow gaps double, so at 60 s the next judge is ~18 s away and a lower bound alone waits past the window).
        run(600_000, stepMs = 250) { dueAt()?.minus(now())?.let { it in 5_000L..8_000L } == true }
        val due = requireNotNull(dueAt()) { "a slow judge is posted\n${diag()}" }
        val before = readsAt.size
        players(); recordings()
        run(1_000, stepMs = 250)
        players(1); recordings(10)
        run(3_500, stepMs = 100)
        assertEquals("no new first judge for a flap\n${diag()}", before, readsAt.size)
        run(10_000, stepMs = 100) { readsAt.size > before }
        assertTrue(diag(), readsAt.size > before)
        assertTrue("the judge ran when it was due (${readsAt[before] - due} ms off)\n${diag()}", readsAt[before] - due in -100L..300L)
    }

    @Test
    fun `C1 the same audio back after more than 10 s is a new candidate with the full start bound`() {
        telecomRoom(HostReads(gate = false, telecom = roomCall))
        startDetector()
        players(1); recordings(10)
        run(60_000, stepMs = 250)
        // End it right after a slow judge posted a gap of 20 s or more: a candidate wrongly resumed after the window would then read at that
        // due time, at least 9 s after re-forming, well past the start bound; a new candidate reads at the hold (2 s).
        run(600_000, stepMs = 250) { dueAt()?.minus(now())?.let { it >= 20_000L } == true }
        assertTrue("a slow judge is posted 20 s or more ahead\n${diag()}", (dueAt() ?: 0L) - now() >= 20_000L)
        players(); recordings()
        run(11_000L, stepMs = 250)   // the ruled 10 s window + 1 s, as a literal: the window constant is what the c1-window mutation changes
        readsAt.clear()
        val formed = now()
        players(1); recordings(10)
        run(10_000, stepMs = 100) { readsAt.isNotEmpty() }
        assertTrue(diag(), readsAt.isNotEmpty())
        val took = readsAt.first() - formed
        assertTrue("first judge $took ms after forming (bound ${VoipNormalModePolicy.HOLD_MS + 1_500L})\n${diag()}", took <= VoipNormalModePolicy.HOLD_MS + 1_500L)
    }
}
