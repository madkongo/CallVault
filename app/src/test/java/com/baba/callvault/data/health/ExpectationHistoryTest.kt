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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G12-A2 (design W3-G12 §3.2, §9 ExpectationHistoryTest) on real preferences. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExpectationHistoryTest {

    private lateinit var prefs: SharedPreferences
    private lateinit var history: ExpectationHistory
    private val on = ExpectState(master = true, carrier = true, autoIn = true, autoOut = true)
    private val off = on.copy(master = false)

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = app.getSharedPreferences("cv_setup_health", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
        history = ExpectationHistory(prefs)
    }

    private fun reading(wall: Long, kind: ReadingKind = ReadingKind.SETTINGS, boot: Int = 1) = ClockReading(wall, wall / 10, boot, kind)

    @Test
    fun `nothing is stored until the first seed, which happens only once`() {
        assertNull(history.load().sinceMs)
        assertTrue(history.seedIfAbsent(reading(5_000, ReadingKind.START), on))
        assertFalse("the second seed finds a history and writes nothing", history.seedIfAbsent(reading(9_000, ReadingKind.START), off))
        val loaded = history.load()
        assertEquals(5_000L, loaded.sinceMs)
        assertEquals(listOf(on), loaded.entries.map { it.boundary.state })
    }

    @Test
    fun `a change appends a boundary in order and an equal state appends nothing`() {
        history.seedIfAbsent(reading(5_000, ReadingKind.START), on)
        history.recordChange(reading(6_000), off)
        history.recordChange(reading(6_100), off)
        history.recordChange(reading(7_000), on)
        val loaded = history.load()
        assertEquals(listOf(on, off, on), loaded.entries.map { it.boundary.state })
        assertEquals(listOf(5_000L, 6_000L, 7_000L), loaded.entries.map { it.boundary.wallMs })
        assertEquals("every write keeps a reading", 4, loaded.readings.size)
    }

    @Test
    fun `the app-start repair appends a late entry spanning the previous start when the live state differs`() {
        history.seedIfAbsent(reading(5_000, ReadingKind.START), on)
        assertFalse("equal to the newest entry: nothing appended", history.repairAtStart(reading(8_000, ReadingKind.START), on))
        assertTrue(history.repairAtStart(reading(12_000, ReadingKind.START), off))
        val late = history.load().entries.last().boundary
        assertTrue(late.late)
        assertEquals(off, late.state)
        assertEquals("from the previous start", 8_000L, late.fromWallMs)
        assertEquals(12_000L, late.wallMs)
    }

    @Test
    fun `at most 64 entries are kept and since moves to the oldest kept`() {
        history.seedIfAbsent(reading(1_000, ReadingKind.START), on)
        for (i in 1..70) history.recordChange(reading(1_000L + i * 10), if (i % 2 == 1) off else on)
        val loaded = history.load()
        assertEquals(ExpectationHistory.MAX_ENTRIES, loaded.entries.size)
        assertEquals(loaded.entries.first().boundary.wallMs, loaded.sinceMs)
        assertEquals("the newest change is kept", 1_000L + 70 * 10, loaded.entries.last().boundary.wallMs)
        assertEquals(loaded.entries.map { it.seq }.sorted(), loaded.entries.map { it.seq })
    }

    @Test
    fun `at most 256 readings are kept, oldest first out`() {
        history.seedIfAbsent(reading(1_000, ReadingKind.START), on)
        for (i in 1..300) history.addReading(reading(1_000L + i))
        val readings = history.load().readings
        assertEquals(ExpectationHistory.MAX_READINGS, readings.size)
        assertEquals(1_000L + 300, readings.last().wallMs)
    }

    @Test
    fun `one damaged entry is read as unknown content and hides no other`() {
        history.seedIfAbsent(reading(1_000, ReadingKind.START), on)
        prefs.edit().putString("exp_2", "garbage").putString("exp_3", "7000,700,1,0,1,1,1,0,7000").commit()
        val loaded = history.load()
        assertEquals(listOf(on, null, off), loaded.entries.map { it.boundary.state })
        assertEquals(listOf(2L), loaded.unreadableSeqs)
    }

    @Test
    fun `a repair after an unreadable newest entry appends the live state`() {
        history.seedIfAbsent(reading(1_000, ReadingKind.START), on)
        prefs.edit().putString("exp_2", "garbage").commit()
        assertTrue(history.repairAtStart(reading(9_000, ReadingKind.START), on))
        assertEquals(on, history.load().entries.last().boundary.state)
    }

    /** Preferences whose editor refuses apply(): a write that does not commit is a write a dying phone can lose. */
    private class CommitOnlyPrefs(private val real: SharedPreferences) : SharedPreferences by real {
        override fun edit(): SharedPreferences.Editor = CommitOnlyEditor(real.edit())
    }

    private class CommitOnlyEditor(private val inner: SharedPreferences.Editor) : SharedPreferences.Editor by inner {
        override fun apply() = throw AssertionError("apply() used: the write is not committed")
        override fun putString(key: String?, value: String?) = apply { inner.putString(key, value) }
        override fun putLong(key: String?, value: Long) = apply { inner.putLong(key, value) }
        override fun putInt(key: String?, value: Int) = apply { inner.putInt(key, value) }
        override fun putBoolean(key: String?, value: Boolean) = apply { inner.putBoolean(key, value) }
        override fun remove(key: String?) = apply { inner.remove(key) }
    }

    @Test
    fun `every write of the history commits and none uses apply`() {
        val strict = ExpectationHistory(CommitOnlyPrefs(prefs))
        assertTrue(strict.seedIfAbsent(reading(5_000, ReadingKind.START), on))
        assertTrue(strict.recordChange(reading(6_000), off))
        assertTrue(strict.addReading(reading(6_500, ReadingKind.SHUTDOWN)))
        strict.repairAtStart(reading(9_000, ReadingKind.START, boot = 2), on)
        assertTrue(history.load().readings.any { it.kind == ReadingKind.SHUTDOWN })
    }
}
