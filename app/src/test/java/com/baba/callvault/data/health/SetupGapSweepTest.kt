/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.system.storage.repair.ClockChangeLog
import com.baba.callvault.utils.safelog.SafeLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G12-A2 (design W3-G12 §3.2, §9 GapSweepHistoryTest): the whole sweep on real preferences. Case (a): a call taken while recording was off
 * and switched on again before Home opens is no gap. Case (b): a real miss followed by switching recording off is a gap. A
 * call before the history is counted, an observed one is not, and an unreadable history keeps every call pending with the
 * watermark held.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SetupGapSweepTest {

    private class FlakyPrefs(private val real: SharedPreferences, var failing: Boolean = false) : SharedPreferences by real {
        override fun getAll(): MutableMap<String, *> = if (failing) throw IllegalStateException("prefs unreadable") else real.all
    }

    private companion object {
        const val BASE_MS = 1_764_000_000_000L
    }

    private lateinit var real: SharedPreferences
    private lateinit var flaky: FlakyPrefs
    private val logged = mutableListOf<String>()
    private val on = ExpectState(master = true, carrier = true, autoIn = true, autoOut = true)
    private val off = on.copy(master = false)
    private var live = on
    private var clockLog: () -> List<ClockChangeLog.Line>? = { null }

    /** The sweep's own reading: the boot it reports, and the point where its elapsed clock started (wall minus elapsed, steady inside a boot). */
    private var bootNow = 5
    private var zeroOfBootNow = BASE_MS - 1_000L

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        real = app.getSharedPreferences("cv_setup_health", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
        flaky = FlakyPrefs(real)
        logged.clear()
        live = on
        clockLog = { null }
        bootNow = 5
        zeroOfBootNow = BASE_MS - 1_000L
    }

    /** Real epoch times: the log prints a stamp only when it is one (a small number prints as unknown). */
    private fun s(seconds: Long) = BASE_MS + seconds * 1_000L

    private fun sweep(): SetupGapSweep {
        val history = ExpectationHistory(flaky)
        return SetupGapSweep(
            history = history, unchecked = UncheckedCalls(real), liveState = { live },
            takeReading = { kind -> ClockReading(s(100_000), s(100_000) - zeroOfBootNow, bootNow, kind) }, clockLog = { clockLog() },
            log = { logged += it.render() }, nowMs = { s(100_000) },
        )
    }

    /** A reading on a steady clock: the wall clock minus the elapsed clock is the same at every reading, as in a boot with no clock step. */
    private fun reading(wall: Long, kind: ReadingKind) = ClockReading(wall, wall - BASE_MS + 1_000L, 5, kind)

    private fun seed(vararg changes: Pair<Long, ExpectState>) {
        val history = ExpectationHistory(real)
        history.seedIfAbsent(reading(s(1_000), ReadingKind.START), on)
        changes.forEach { (wall, state) -> history.recordChange(reading(wall, ReadingKind.SETTINGS), state) }
    }

    private fun call(at: Long, incoming: Boolean = true, row: Long = at) = CallLogEntry(at, 60, incoming, null, rowId = row)

    private fun facts(watermark: Long = 0L) = HealthFacts(sweepWatermark = watermark, observedCallEnds = listOf(s(900)))

    @Test
    fun `case a - a call taken while recording was off is no gap once recording is switched on again`() {
        seed(s(5_000) to off, s(9_000) to on)
        val result = sweep().run(listOf(call(s(6_000))), facts(), windowStart = s(1_000))
        assertTrue(result.gaps.isEmpty())
        assertEquals(1, result.notExpectedCount)
        assertEquals(s(6_000), result.newWatermark)
    }

    @Test
    fun `case b - a real miss followed by switching recording off stays a gap`() {
        live = off
        seed(s(5_000) to off)
        val result = sweep().run(listOf(call(s(3_000))), facts(), windowStart = s(1_000))
        assertEquals(listOf(s(3_000)), result.gaps.map { it.startedAt })
        assertTrue(logged.any { it.startsWith("gap sweep: 1 unobserved calls read, 1 expected, 0 not expected, 0 not judged") })
        assertTrue(logged.any { it.contains("callAt=${s(3_000)}") && it.startsWith("gap: ") })
    }

    @Test
    fun `a call before the history is not judged, counted, and the watermark passes it`() {
        seed()
        val result = sweep().run(listOf(call(s(700))), facts(), windowStart = s(100))
        assertEquals(listOf(NotJudgedWhy.BEFORE_HISTORY), result.notJudged.map { it.why })
        assertEquals(s(700), result.newWatermark)
        assertEquals(1, UncheckedCalls(real).count(s(100_000)))
    }

    @Test
    fun `an observed call needs no expectation and is not counted`() {
        seed()
        val observed = call(s(1_500)).copy(durationSeconds = 60)
        val result = sweep().run(listOf(observed), HealthFacts(observedCallEnds = listOf(s(1_560))), windowStart = s(1_000))
        assertEquals(0, result.unobservedRead)
        assertTrue(result.notJudged.isEmpty())
        assertTrue(logged.isEmpty())
    }

    @Test
    fun `an unreadable history keeps the call pending and the watermark below it until the next sweep reads it`() {
        seed()
        val entries = listOf(call(s(2_000)), call(s(3_000)))
        flaky.failing = true
        val first = sweep().run(entries, facts(watermark = s(1_500)), windowStart = s(1_000))
        assertEquals(listOf(s(2_000), s(3_000)), first.pending.map { it.startedAt }.sorted())
        assertEquals("below the oldest pending call, never below where it was", s(2_000) - 1, first.newWatermark)
        assertTrue(first.gaps.isEmpty())
        assertTrue(logged.any { it.contains("(read failed: HISTORY)") })
        flaky.failing = false
        val second = sweep().run(entries, facts(watermark = first.newWatermark), windowStart = s(1_000))
        assertEquals(2, second.gaps.size)
        assertEquals(s(3_000), second.newWatermark)
    }

    @Test
    fun `the first sweep before any seed seeds the history from the live settings`() {
        val result = sweep().run(listOf(call(s(200_000))), facts(), windowStart = s(1))
        assertEquals("the call is after the seed time and the live state expects it", 1, result.gaps.size)
    }

    @Test
    fun `a change within ninety seconds of the call that disagrees is told as not judged and counted`() {
        seed(s(5_000) to off)
        val result = sweep().run(listOf(call(s(5_000) + 30_000)), facts(), windowStart = s(1_000))
        assertEquals(listOf(NotJudgedWhy.AMBIGUOUS), result.notJudged.map { it.why })
        assertTrue(logged.any { it.startsWith("not judged: callAt=") && it.endsWith("why=AMBIGUOUS") })
        assertEquals(1, UncheckedCalls(real).count(s(100_000)))
    }

    @Test
    fun `at most ten not-judged calls get a line per sweep`() {
        seed(s(5_000) to off)
        val entries = (0 until 15).map { call(s(5_000) + 1_000L * it, row = it.toLong()) }
        sweep().run(entries, facts(), windowStart = s(1_000))
        assertEquals(10, logged.count { it.startsWith("not judged:") })
    }

    @Test
    fun `the lines of a sweep carry no free text and a stamp only under callAt`() {
        seed(s(5_000) to off)
        sweep().run(listOf(call(s(3_000)), call(s(5_000) + 10_000)), facts(), windowStart = s(1_000))
        val all = logged.joinToString("\n")
        assertTrue(all, Regex("""\d{13}""").findAll(all).all { all.substring(maxOf(0, it.range.first - 7), it.range.first) == "callAt=" })
    }

    // ---- The clock evidence reaching the verdict through the whole sweep (round 1, finding 3) ----

    /** Boot 5 steps into boot 6 with the wall clock two hours back: a call stamped in the doubly covered range is not judged. */
    private fun rebootWithClockTwoHoursBack() {
        seed(s(5_000) to off)
        val history = ExpectationHistory(real)
        history.addReading(reading(s(6_000), ReadingKind.SHUTDOWN))
        val wall6 = s(6_000) - 7_200_000L
        history.addReading(ClockReading(wall6, 5_000L, 6, ReadingKind.START))
        bootNow = 6
        zeroOfBootNow = wall6 - 5_000L
    }

    @Test
    fun `a reboot with the clock two hours back leaves the call in the doubly covered range not judged`() {
        rebootWithClockTwoHoursBack()
        val result = sweep().run(listOf(call(s(5_500))), facts(), windowStart = s(1_000))
        assertEquals(listOf(NotJudgedWhy.AMBIGUOUS), result.notJudged.map { it.why })
        assertTrue(result.gaps.isEmpty())
        assertEquals(s(5_500), result.newWatermark)
        assertEquals(1, UncheckedCalls(real).count(s(100_000)))
    }

    @Test
    fun `the same call without that reboot is judged by the settings of its time`() {
        seed(s(5_000) to off)
        val result = sweep().run(listOf(call(s(5_500))), facts(), windowStart = s(1_000))
        assertTrue(result.notJudged.isEmpty())
        assertEquals(1, result.notExpectedCount)
        assertEquals(0, UncheckedCalls(real).count(s(100_000)))
    }

    @Test
    fun `a boot that ended with no shutdown reading holds a call near a disagreeing change`() {
        seed(s(5_000) to off)
        val history = ExpectationHistory(real)
        val wall6 = s(5_100)
        history.addReading(ClockReading(wall6, 5_000L, 6, ReadingKind.START))
        bootNow = 6
        zeroOfBootNow = wall6 - 5_000L
        val result = sweep().run(listOf(call(s(5_100))), facts(), windowStart = s(1_000))
        assertEquals(listOf(NotJudgedWhy.BOOT_NO_SHUTDOWN_READING), result.notJudged.map { it.why })
        assertTrue(result.gaps.isEmpty())
        assertEquals(s(5_100), result.newWatermark)
        assertEquals(1, UncheckedCalls(real).count(s(100_000)))
    }

    @Test
    fun `a clock log that throws leaves the app's own readings in charge`() {
        rebootWithClockTwoHoursBack()
        clockLog = { throw IllegalStateException("unreadable") }
        val result = sweep().run(listOf(call(s(5_500))), facts(), windowStart = s(1_000))
        assertEquals(listOf(NotJudgedWhy.AMBIGUOUS), result.notJudged.map { it.why })
        assertEquals(s(5_500), result.newWatermark)
    }

    @Test
    fun `a torn clock line adds nothing`() {
        seed(s(5_000) to off)
        clockLog = { listOf(ClockChangeLog.Line(elapsedMs = 50_000_000L, wallMs = BASE_MS + 1_000_000L, bootCount = -1)) }
        val result = sweep().run(listOf(call(s(6_000))), facts(), windowStart = s(1_000))
        assertTrue(result.notJudged.isEmpty())
        assertEquals(1, result.notExpectedCount)
    }

    @Test
    fun `a time changed line from the clock log is a reading that exposes a step the app did not see`() {
        seed(s(5_000) to off)
        // Elapsed 50 000 s into the boot, the wall clock one hour back of where the steady clock puts it.
        val elapsed = 50_000_000L
        val wall = zeroOfBootNow + elapsed - 3_600_000L
        clockLog = { listOf(ClockChangeLog.Line(elapsedMs = elapsed, wallMs = wall, bootCount = 5)) }
        val result = sweep().run(listOf(call(s(6_000))), facts(), windowStart = s(1_000))
        assertEquals(listOf(NotJudgedWhy.AMBIGUOUS), result.notJudged.map { it.why })
        assertTrue(result.gaps.isEmpty())
    }

    @Test
    fun `a call log whose id order goes backwards is told as the call log going back`() {
        seed(s(10_020) to off)
        val newerFirst = call(s(10_000), row = 1L)
        val olderLater = call(s(9_900), row = 2L)
        val result = sweep().run(listOf(newerFirst, olderLater), facts(), windowStart = s(1_000))
        assertEquals(listOf(NotJudgedWhy.CALL_LOG_WENT_BACK), result.notJudged.map { it.why })
        assertEquals("the call before the range is judged by its own settings and is a gap", listOf(s(9_900)), result.gaps.map { it.startedAt })
        assertEquals(s(10_000), result.newWatermark)
        assertEquals(1, UncheckedCalls(real).count(s(100_000)))
    }
}
