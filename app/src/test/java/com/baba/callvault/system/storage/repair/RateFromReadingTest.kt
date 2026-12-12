package com.baba.callvault.system.storage.repair

import com.baba.callvault.system.storage.repair.RateFromReading.Decision
import com.baba.callvault.system.storage.repair.RateFromReading.Reading
import com.baba.callvault.system.storage.repair.RateFromReading.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** §3c.3 (E2, r2 N1, R3-1..R3-3): the reading is an upper bound only; a wrong rate is never decided. */
class RateFromReadingTest {

    private val candidates = AacRawParser.CANDIDATE_RATES.toList()
    /** After the swb tables, only 48 and 44.1 survive for a 48/44.1 stream. */
    private val survivors = listOf(48_000, 44_100)

    private fun frames(seconds: Double, rate: Int) = (seconds * rate / 1024).toLong()
    private fun reading(ms: Long) = Reading(ms, Source.ELAPSED)

    @Test
    fun `a 48 kHz file whose reading is its true length decides 48`() {
        assertEquals(Decision.Decided(48_000), RateFromReading.decide(frames(60.0, 48_000), survivors, reading(60_000)))
    }

    @Test
    fun `a 48 kHz file with the reading 9 percent long (a ring) is AMBIGUOUS, never 44_1`() {
        val d = RateFromReading.decide(frames(60.0, 48_000), survivors, reading(65_400))
        assertTrue(d is Decision.Ambiguous)
    }

    @Test
    fun `a 48 kHz file paused for 8 percent is AMBIGUOUS`() {
        assertTrue(RateFromReading.decide(frames(55.2, 48_000), survivors, reading(60_000)) is Decision.Ambiguous)
    }

    @Test
    fun `a 2_5_1 file whose mtime is the late publish is AMBIGUOUS`() {
        val r = RateFromReading.reading(inputs(folder = true, callStart = 0L, mtime = 5 * 60_000L + 30_000L))
        assertTrue(RateFromReading.decide(frames(30.0, 48_000), survivors, r) is Decision.Ambiguous)
    }

    @Test
    fun `a 44_1 kHz file is AMBIGUOUS for any reading`() {
        val f = frames(60.0, 44_100)
        // A true reading is never shorter than the audio.
        for (l in listOf(60_000L, 61_000L, 65_000L, 70_000L, 600_000L)) {
            assertTrue("L=$l", RateFromReading.decide(f, survivors, reading(l)) is Decision.Ambiguous)
        }
    }

    @Test
    fun `no reading, zero, negative or over a day is AMBIGUOUS`() {
        val f = frames(10.0, 48_000)
        assertTrue(RateFromReading.decide(f, survivors, Reading(null, Source.NONE)) is Decision.Ambiguous)
        assertTrue(RateFromReading.decide(f, survivors, reading(0)) is Decision.Ambiguous)
        assertTrue(RateFromReading.decide(f, survivors, reading(-5)) is Decision.Ambiguous)
        assertTrue(RateFromReading.decide(f, survivors, reading(RateFromReading.MAX_SPAN_MS + 1)) is Decision.Ambiguous)
    }

    @Test
    fun `a reading shorter than the audio is AMBIGUOUS`() {
        assertTrue(RateFromReading.decide(frames(60.0, 48_000), survivors, reading(40_000)) is Decision.Ambiguous)
    }

    @Test
    fun `elapsed stamps win over a wall clock set back 5 percent mid-call`() {
        // Wall: start at 100_000, the clock set back 3 s mid-call, mtime then reads 157_000 for a 60 s call.
        val r = RateFromReading.reading(inputs(elapsedStart = 1_000L, journalStamp = 60_500L, wallStart = 100_000L, mtime = 157_000L, changed = true))
        assertEquals(Source.ELAPSED, r.source)
        assertEquals(Decision.Decided(48_000), RateFromReading.decide(frames(60.0, 48_000), survivors, r))
    }

    @Test
    fun `a true 44_1 kHz file with the wall clock set back and elapsed stamps is still AMBIGUOUS`() {
        val r = RateFromReading.reading(inputs(elapsedStart = 1_000L, journalStamp = 60_500L, wallStart = 100_000L, mtime = 157_000L))
        assertTrue(RateFromReading.decide(frames(60.0, 44_100), survivors, r) is Decision.Ambiguous)
    }

    @Test
    fun `wall fallback with a clock change in the call's window is AMBIGUOUS`() {
        val r = RateFromReading.reading(inputs(wallStart = 100_000L, mtime = 160_000L, changed = true))
        assertEquals(null, r.lengthMs)
        assertTrue(RateFromReading.decide(frames(60.0, 48_000), survivors, r) is Decision.Ambiguous)
    }

    @Test
    fun `wall fallback in the same boot with wall and elapsed spans differing by more than 2 s is AMBIGUOUS`() {
        val r = RateFromReading.reading(
            inputs(elapsedStart = 1_000L, wallStart = 100_000L, mtime = 160_000L, journalStamp = null, wallNow = 200_000L, elapsedNow = 104_000L),
        )
        assertEquals("wall_moved", r.why)
    }

    @Test
    fun `note and journal from different boots do not use elapsed`() {
        val r = RateFromReading.reading(inputs(elapsedStart = 1_000L, journalStamp = 60_500L, journalBoot = 6, wallStart = 100_000L, mtime = 160_500L))
        assertEquals(Source.WALL_STAGED, r.source)
    }

    @Test
    fun `a power loss - the journal cut mid-way with stamps in the call's boot still gives the elapsed reading`() {
        val r = RateFromReading.reading(inputs(elapsedStart = 1_000L, journalStamp = 30_000L, wallStart = null, mtime = null))
        assertEquals(Reading(30_000L, Source.ELAPSED), r)
    }

    @Test
    fun `a 2_5_1 file with the clock set back mid-call decides at worst 48 (D17, a kept original)`() {
        // Undetectable (R3-3): only the span checks apply. A true 44.1 file read as 60 s of 48 kHz audio over a reading the set-back made
        // 3 s short still reads as 48 at most; the caller publishes it as REPAIRED_UNVERIFIED and keeps the original (CutOffRepairTest).
        val r = RateFromReading.reading(inputs(folder = true, callStart = 0L, mtime = 62_000L))
        val d = RateFromReading.decide(frames(65.3, 44_100), survivors, r)
        assertTrue(d is Decision.Decided && d.rate == 48_000 || d is Decision.Ambiguous)
    }

    @Test
    fun `property - for any true rate and any reading at least the true length, the decision is the true rate or AMBIGUOUS`() {
        val rnd = java.util.Random(432)
        repeat(20_000) {
            val trueRate = candidates[rnd.nextInt(candidates.size)]
            val seconds = 1.0 + rnd.nextDouble() * 3600
            val f = frames(seconds, trueRate)
            val trueMs = RateFromReading.durationMs(f, trueRate)
            val l = trueMs + (rnd.nextDouble() * trueMs * 0.5).toLong()
            val d = RateFromReading.decide(f, candidates, reading(l))
            assertTrue("$trueRate $seconds s L=$l -> $d", d is Decision.Ambiguous || (d as Decision.Decided).rate == trueRate)
        }
    }

    private fun inputs(
        elapsedStart: Long? = null, journalStamp: Long? = null, journalBoot: Int = 5, wallStart: Long? = null, mtime: Long? = null,
        folder: Boolean = false, callStart: Long? = null, changed: Boolean = false, wallNow: Long = 10_000_000L, elapsedNow: Long = 10_000_000L - 99_000L,
    ) = RateFromReading.Inputs(
        noteStartedElapsedMs = elapsedStart, noteBootCount = if (elapsedStart != null) 5 else null, noteStartedWallMs = wallStart,
        journalBootCount = journalBoot, journalLastStampMs = journalStamp, rawLastModifiedMs = mtime,
        folderCallStartMs = callStart, isFolderFile = folder, wallNowMs = wallNow, elapsedNowMs = elapsedNow, bootNow = 5,
        clockChangedDuringCall = changed,
    )
}
