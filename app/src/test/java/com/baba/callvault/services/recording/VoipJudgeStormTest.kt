/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #579 round 3, T2 and T3 and the steady-state rates: the real detector under callback storms, simulated time. A judge costs a
 * lookup (the recorder's live read, or a dumpsys audio on SDK 30 and 31); the numbers are lookups, and dumps where the dump path is the point.
 * The five fast judges of a candidate are the first judges of its first minute, so the slow-phase counts are the lookups minus five.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipJudgeStormTest : VoipJudgeRigBase() {

    private val minute = 60_000L
    private val hour = 60 * minute
    private val fastJudges = 5

    @After
    fun restoreCap() { VoipOwnersReader.dumpCapMs = VoipOwnersReader.DUMP_CAP_MS }

    private fun rate(name: String, value: Int) = println("RATE $name = $value")

    /** Callbacks every [stepMs], [repeats] identical lists each (A14+ delivers 3 or 4 per play). */
    private fun storm(durationMs: Long, stepMs: Long, repeats: Int = 1, piid: (Long) -> Int = { 1 }) {
        var at = 0L
        run(durationMs, stepMs, each = { repeat(repeats) { players(piid(at)) }; at += stepMs })
    }

    @Test
    fun `T2 pinned, callbacks every 100 ms with duplicate lists for 20 minutes cost at most 8 slow judges`() {
        host(live = { lineRecordingOnly })
        startDetector()
        players(1); recordings(10)
        storm(20 * minute, 100, repeats = 3)
        rate("pinned 20 min, 10 callbacks/s x3 duplicates: lookups", lookups)
        assertFalse(log(), detected())
        assertTrue("slow judges in 20 minutes: ${lookups - fastJudges}", lookups - fastJudges <= 8)
        assertTrue("it never gives up: $lookups", lookups >= fastJudges + 5)
    }

    @Test
    fun `T2 pinned, one hour costs at most 20 judges, 15 of them slow`() {
        host(live = { lineRecordingOnly })
        startDetector()
        players(1); recordings(10)
        storm(hour, 1_000, repeats = 3)
        rate("pinned 1 h lookups", lookups)
        assertTrue("lookups in an hour: $lookups", lookups <= 20)
        assertTrue(lookups >= 18)
    }

    @Test
    fun `T2 flap, the player vanishes and returns every 3 seconds for 20 minutes, at most 9 slow judges`() {
        host(live = { lineRecordingOnly })
        startDetector()
        recordings(10)
        var t = 0L
        run(20 * minute, 100, each = { players(*(if (t % 3_200L < 3_000L) intArrayOf(1) else intArrayOf())); t += 100 })
        rate("flap 20 min lookups", lookups)
        assertTrue("slow judges in 20 minutes: ${lookups - fastJudges}", lookups - fastJudges <= 9)
    }

    @Test
    fun `rate a, the same flap for an hour costs the same as the pinned hour, at most 22 judges`() {
        host(live = { lineRecordingOnly })
        startDetector()
        recordings(10)
        var t = 0L
        run(hour, 100, each = { players(*(if (t % 3_200L < 3_000L) intArrayOf(1) else intArrayOf())); t += 100 })
        rate("flap 1 h lookups", lookups)
        assertTrue("lookups in an hour: $lookups\n${diag()}", lookups <= 22)
        assertTrue("it never gives up: $lookups", lookups >= 15)
    }

    @Test
    fun `T2c, the pair re-forms every 5 seconds for an hour with the same signatures, at most 22 judges and on the dump path at most 22 dumps`() {
        host(live = { oldRecorderLive }, dump = { blindDump })
        startDetector()
        var t = 0L
        run(hour, 250, each = {
            val alive = t % 5_000L < 4_000L
            if (alive) { players(1); recordings(10) } else { players(); recordings() }
            t += 250
        })
        rate("re-form 5 s, same sig, 1 h: lookups", lookups)
        rate("re-form 5 s, same sig, 1 h: dumps", dumpCalls.get())
        assertTrue("judges: $lookups", lookups <= 22)
        assertTrue("dumps: ${dumpCalls.get()}", dumpCalls.get() <= 22)
    }

    @Test
    fun `T2c live path, the pair re-forms every 5 seconds with a new signature each time, at most 720 live reads plus the racy retries in the hour and no dump`() {
        host(live = { lineRecordingOnly })
        startDetector()
        var t = 0L
        var piid = 0
        run(hour, 250, each = {
            val alive = t % 5_000L < 4_000L
            if (alive) { if (t % 5_000L == 0L) piid++; players(piid); recordings(10) } else { players(); recordings() }
            t += 250
        })
        rate("re-form 5 s, NEW sig each time, 1 h: live reads", liveCalls.get())
        assertEquals(0, dumpCalls.get())
        // Round 4, R1 table "re-form 5 s NEW sig" row and ruling D1: every new signature is a new candidate with its own first judge (I1):
        // 720 an hour. On top of them, the racy fast retry of a missing side (NO_VOICE_* while the app sees the pair) is a WHOLE-PROCESS
        // allowance: it runs only while the process-wide try count is under MAX_FAST_JUDGE_TRIES, so it adds at most
        // MAX_FAST_JUDGE_TRIES - 1 reads in the life of the history, not per hour and not per candidate (coordinator ruling on T2c).
        val bound = 720 + (VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES - 1)
        assertTrue("live reads: ${liveCalls.get()} (bound $bound)", liveCalls.get() <= bound)
    }

    private fun dumpHours(label: String, hostDump: () -> String?, newSigEveryMs: Long, maxHour1: Int = 19, maxHour2: Int = 12, minHour2: Int = 8) {
        val starts = ArrayList<Long>()
        host(live = { oldRecorderLive }, dump = { starts += now(); hostDump() })
        startDetector()
        recordings(10)
        var t = 0L
        var hour1 = 0
        run(2 * hour, 250, each = {
            if (t == hour) hour1 = dumpCalls.get()
            players(1 + (t / newSigEveryMs).toInt())
            t += 250
        })
        val hour2 = dumpCalls.get() - hour1
        rate("$label hour 1 dumps", hour1)
        rate("$label hour 2 dumps", hour2)
        println("RATE $label dump starts at s: ${starts.map { it / 1000 }}")
        assertFalse(diag(), detected())
        assertTrue("$label hour 1: $hour1\n${diag()}", hour1 <= maxHour1)
        assertTrue("$label hour 1 never gives up: $hour1\n${diag()}", hour1 >= 15)
        assertTrue("$label hour 2: $hour2", hour2 <= maxHour2)
        assertTrue("$label hour 2 never gives up: $hour2 at ${starts.map { it / 1000 }}\n${diag()}", hour2 >= minHour2)
    }

    @Test
    fun `T3, a dump that gives nothing at 21 seconds, with a new signature every 20 seconds, costs at most 19 dumps in hour 1 and 12 in hour 2`() {
        dumpHours("dump null at 21 s", dumpTakes(21_000L) { null }, newSigEveryMs = 20_000L)
    }

    @Test
    fun `rate b, a dump that always fails at once, with a new signature every 5 seconds`() {
        dumpHours("dump fails at once", { null }, newSigEveryMs = 5_000L, maxHour1 = 22, maxHour2 = 14)
    }

    @Test
    fun `rate b2, a binder that always throws runs no dump and is asked about once a gap`() {
        val service = host(live = { oldRecorderLive })
        io.mockk.every { service.diagnosticDump("voip_owners", any()) } answers { dumpCalls.incrementAndGet(); throw android.os.DeadObjectException() }
        startDetector()
        players(1); recordings(10)
        storm(hour, 1_000)
        rate("binder throws 1 h attempts", dumpCalls.get())
        assertTrue("attempts: ${dumpCalls.get()}", dumpCalls.get() <= 20)
        assertTrue(dumpCalls.get() >= 15)
    }

    @Test
    fun `rate c, a host that hangs on its first dump gets one dump ever, and the judge keeps its slow pace without it`() {
        VoipOwnersReader.dumpCapMs = 100L
        host(live = { oldRecorderLive }, dump = dumpHangs())
        startDetector()
        players(1); recordings(10)
        storm(hour, 1_000)
        rate("host hangs 1 h dumps", dumpCalls.get())
        assertEquals("one dump ever: the next calls found the slot taken", 1, dumpCalls.get())
        assertTrue("the hang is said in the always-on log, once at least:\n${log()}", log().contains("recorder host did not answer the audio dump"))
        assertFalse(detected())
    }
}
