/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics.battery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B (design W3-G12 §3.5, N2-110): the start attempts are counted over the whole period, charger time included, so
 * they are divided by the period's WALL-CLOCK hours, from the later of the period's start and the log's first line. A
 * charger-heavy day no longer reads as a burst. With no start time from Android there is no rate and no reason.
 */
class StartRateWallClockTest {

    private val hour = 3_600_000L
    private val since = 1_795_161_600_000L

    /** 2 h on battery out of a 24 h period: the rest on the charger. */
    private fun use(sinceMillis: Long? = since) = BatteryUse(
        sinceMillis = sinceMillis, onBatteryMs = 2 * hour, screenOffMs = hour, screenOnMs = hour,
        dropLowPercent = 5, dropHighPercent = 6, computedDrainMah = 500.0, recorderUid = 2000,
        app = UidUse(10234, cpuUserMs = 1_000), shell = UidUse(2000, cpuUserMs = 1_000), root = null, notes = emptyList(),
    )

    private val counts = RecorderActivityCounts.LogCounts(launchAttempts = 10, relaunches = 3, adbRebuilds = 0, logStartMillis = since)

    @Test
    fun aChargerHeavyPeriodGivesTheWallClockRateAndSaysSo() {
        val now = since + 24 * hour
        // 10 starts in 24 wall-clock hours is under 2 an hour; over the 2 hours on battery it was 5 an hour.
        assertEquals(BatteryUseReport.NORMAL, BatteryUseReport.verdict(use(), counts, nowMs = now))
        val lines = BatteryUseReport.lines(use(), counts, nowMs = now)
        assertTrue(lines.toString(), "10 recorder start attempts in 24.0 h of log (wall clock, charger time included)." in lines)
        val busy = counts.copy(launchAttempts = 60)
        assertEquals(
            "high: 60 recorder start attempts in 24.0 h of log (wall clock, charger time included)",
            BatteryUseReport.verdict(use(), busy, nowMs = now),
        )
    }

    @Test
    fun aLogShorterThanThePeriodCountsFromItsFirstLine() {
        val now = since + 24 * hour
        val shortLog = counts.copy(launchAttempts = 30, logStartMillis = now - 10 * hour)
        assertTrue(BatteryUseReport.verdict(use(), shortLog, nowMs = now).contains("30 recorder start attempts in 10.0 h of log"))
    }

    @Test
    fun noStartTimeMeansNoRateAndNoReason() {
        val now = since + 24 * hour
        val busy = counts.copy(launchAttempts = 500)
        val v = BatteryUseReport.verdict(use(null), busy, nowMs = now)
        assertFalse(v, v.contains("start attempts"))
        val lines = BatteryUseReport.lines(use(null), busy, nowMs = now)
        assertTrue(lines.toString(), "500 recorder start attempts in the log (no rate: Android gave no start time for the period)." in lines)
    }
}
