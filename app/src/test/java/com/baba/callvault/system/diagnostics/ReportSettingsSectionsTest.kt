/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.health.ClockReading
import com.baba.callvault.data.health.ExpectState
import com.baba.callvault.data.health.ExpectationHistory
import com.baba.callvault.data.health.ReadingKind
import com.baba.callvault.system.diagnostics.battery.BatteryUseCollector
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G12-A2 (design W3-G12 §3.1-§3.2, §9 ReportSettingsBlockTest / ExpectationHistory section): the real report carries the settings
 * block in its header and the settings history with the clock evidence after the decisions, and none of them carries a private value.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReportSettingsSectionsTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val on = ExpectState(master = true, carrier = true, autoIn = true, autoOut = true)

    @Before
    fun setUp() {
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "call_decisions.txt").delete()
        app.getSharedPreferences("cv_setup_health", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() = AlwaysOnWriter.resetForTest()

    private fun report(): String = runBlocking {
        AppLogger.buildShareableReport(app) {
            BatteryUseCollector.section(BatteryUseCollector.Fetched(null, "not read in this test"), "com.baba.callvault", 10234, null)
        }
    }!!.readText()

    @Test
    fun `the header carries the settings block and the history sections follow the decisions`() {
        val history = ExpectationHistory.of(app)
        history.seedIfAbsent(ClockReading(1_764_000_000_000L, 5_000, 7, ReadingKind.START), on)
        history.recordChange(ClockReading(1_764_000_100_000L, 105_000, 7, ReadingKind.SETTINGS), on.copy(master = false))
        history.repairAtStart(ClockReading(1_764_000_200_000L, 5_000, 8, ReadingKind.START), on)
        val text = report()
        val block = text.indexOf(ReportSettingsBlock.HEADING)
        val decisions = text.indexOf("Call decisions and settings changes (always on)")
        val historyAt = text.indexOf(ReportSettingsHistory.HISTORY_HEADING)
        val clockAt = text.indexOf(ReportSettingsHistory.CLOCK_HEADING)
        assertTrue(text, block in 0 until decisions)
        assertTrue(text, decisions in 0 until historyAt)
        assertTrue(text, historyAt in 0 until clockAt)
        assertTrue(text, text.contains("since changedAt=1764000000000 ms"))
        assertTrue(text, text.contains("changedAt=1764000100000 ms boot=7 master=off calls=on autoIn=on autoOut=on"))
        assertTrue("the repaired entry is marked", Regex("""changedAt=1764000200000 ms boot=8 master=on calls=on autoIn=on autoOut=on late""").containsMatchIn(text))
        assertTrue("the boot change left no shutdown reading", text.contains("clock: boot 7 ended without a shutdown reading (last reading at lastReadingAt=1764000100000 ms)"))
    }

    @Test
    fun `readings that only jitter by a millisecond or slew by seconds print no step found`() {
        val six = 6 * 60 * 60 * 1_000L
        val base = 1_764_000_000_000L
        val readings = listOf(
            ClockReading(base, 100_000, 7, ReadingKind.SWEEP),
            ClockReading(base + six - 1, 100_000 + six, 7, ReadingKind.SWEEP),
            ClockReading(base + 2 * six - 3_001, 100_000 + 2 * six, 7, ReadingKind.SWEEP),
        )
        val lines = ReportSettingsHistory.clock(readings, emptyList())
        assertTrue(lines.toString(), lines.contains("clock: no step found"))
        assertFalse(lines.toString(), lines.any { it.contains("went back") })
    }

    @Test
    fun `a real step back of ten minutes is printed and no step found is not`() {
        val base = 1_764_000_000_000L
        val readings = listOf(
            ClockReading(base, 100_000, 7, ReadingKind.SWEEP),
            ClockReading(base + 60_000 - 600_000L, 160_000, 7, ReadingKind.SWEEP),
        )
        val lines = ReportSettingsHistory.clock(readings, emptyList())
        assertTrue(lines.toString(), lines.any { it.startsWith("clock: the clock went back by 600000 ms in boot 7") })
        assertFalse(lines.toString(), lines.contains("clock: no step found"))
    }

    @Test
    fun `a history that cannot be read says so instead of an empty section`() {
        val lines = ReportSettingsHistory.history(null) + ReportSettingsHistory.clock(null, emptyList())
        assertEquals(2, lines.count { it == "could not be read" })
        assertEquals(1, ReportSettingsHistory.history(ExpectationHistory.Loaded(null, emptyList(), emptyList())).count { it == "no history yet" })
    }

    @Test
    fun `no private value reaches the settings block or the history sections of a real report`() {
        val prefs = AppPreferences(app)
        prefs.setVoipExcludedPackages(setOf("com.secret.datingapp"))
        prefs.setIgnoredContactsIncoming(setOf("0544557278", "Dana Levi"))
        app.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE).edit()
            .putString("recording_folder_uri", "content://x/tree/primary%3AFamilyPhotos").putString("file_name_template", "Dana_{number}").commit()
        val text = report()
        val ours = text.substring(text.indexOf(ReportSettingsBlock.HEADING), text.indexOf("--- Phone power ---"))
        listOf("datingapp", "0544557278", "Dana", "Levi", "FamilyPhotos", "content://").forEach { assertFalse("$it in $ours", ours.contains(it)) }
    }
}
