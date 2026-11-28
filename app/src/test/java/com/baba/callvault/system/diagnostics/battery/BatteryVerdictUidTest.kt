/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics.battery

import com.baba.callvault.system.diagnostics.RecorderUid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B (design W3-G12 §3.5, N2-093): under a root recorder the shell row is adbd and tools, and root's own row is every
 * root daemon, so neither is the recorder's. The app is judged alone and the verdict says the recorder was not judged:
 * a burning root recorder used to read "looks normal".
 */
class BatteryVerdictUidTest {

    private val hour = 3_600_000L
    private val now = 1_795_161_600_000L + 10 * hour

    private fun use(recorderUid: Int) = BatteryUse(
        sinceMillis = 1_795_161_600_000L, onBatteryMs = 10 * hour, screenOffMs = 5 * hour, screenOnMs = 5 * hour,
        dropLowPercent = 20, dropHighPercent = 21, computedDrainMah = 1_000.0, recorderUid = recorderUid,
        app = UidUse(10234, cpuUserMs = 10_000, cpuSystemMs = 5_000, powerMah = 5.0),
        shell = UidUse(2000, cpuUserMs = 20_000, cpuSystemMs = 10_000, powerMah = 8.0),
        // A root daemon (the recorder or any other) burning 30 minutes of CPU and 400 mAh.
        root = UidUse(0, cpuUserMs = 1_500_000, cpuSystemMs = 300_000, powerMah = 400.0),
        notes = emptyList(),
    )

    @Test
    fun aRootRecorderIsNotReadAsNormal() {
        val v = BatteryUseReport.verdict(use(0), null, RecorderUid.ROOT, now)
        assertFalse(v, v == BatteryUseReport.NORMAL)
        assertEquals("the app looks normal by these numbers; the recorder cannot be judged: it runs as root (uid 0), counted together with every root daemon", v)
        val lines = BatteryUseReport.lines(use(0), null, recorder = RecorderUid.ROOT, nowMs = now)
        assertTrue(lines.toString(), lines.any { it.startsWith("Root uid 0 (the recorder runs as root; also every other root daemon)") })
        assertTrue(lines.toString(), lines.last().endsWith("(limits are estimates)"))
    }

    @Test
    fun anUnknownRecorderSaysItsUidCouldNotBeRead() {
        val v = BatteryUseReport.verdict(use(2000), null, RecorderUid.UNKNOWN, now)
        assertEquals("the app looks normal by these numbers; the recorder cannot be judged: its uid could not be read", v)
    }

    @Test
    fun underARootRecorderTheShellIsNotAddedToTheApp() {
        // The shell's 25 minutes would push app + shell over the CPU limit; without the shell the app alone is fine.
        val busyShell = use(0).copy(shell = UidUse(2000, cpuUserMs = 1_500_000))
        assertTrue(BatteryUseReport.verdict(busyShell, null, RecorderUid.SHELL, now).startsWith("high: CPU"))
        assertEquals(
            "the app looks normal by these numbers; " + BatteryUseReport.ROOT_NOT_JUDGED,
            BatteryUseReport.verdict(busyShell, null, RecorderUid.ROOT, now),
        )
        val busyApp = use(0).copy(app = UidUse(10234, cpuUserMs = 1_500_000))
        assertTrue(BatteryUseReport.verdict(busyApp, null, RecorderUid.ROOT, now).startsWith("the app high: CPU 25m00s in 10h00m on battery"))
    }

    @Test
    fun aShellRecorderIsJudgedAsBefore() {
        assertEquals(BatteryUseReport.NORMAL, BatteryUseReport.verdict(use(2000), null, RecorderUid.SHELL, now))
    }

    @Test
    fun theCutHeaderDecidesTheRecorderAndADisagreementIsUnknown() {
        val rootCut = BatteryCheckin.HEADER + " recorder_uid=0 app_uid=10234\n9,0,l,bt,0,36000000,36000000,36000000,36000000,1795161600000,18000000,18000000\n"
        val header0 = BatteryUseCollector.Fetched(rootCut, null, RecorderUid.ROOT)
        assertEquals(RecorderUid.ROOT, BatteryUseCollector.recorderOf(rootCut, header0))
        assertEquals(RecorderUid.UNKNOWN, BatteryUseCollector.recorderOf(rootCut, header0.copy(recorder = RecorderUid.SHELL)))
        val garbled = BatteryCheckin.HEADER + " recorder_uid=x app_uid=10234\n"
        assertEquals(RecorderUid.UNKNOWN, BatteryUseCollector.recorderOf(garbled, BatteryUseCollector.Fetched(garbled, null)))
        // A raw dump is the app's own ADB shell (standalone only): the shell user. In Shizuku mode it is not shown to be.
        val raw = "9,0,l,bt,0,36000000\n"
        assertEquals(RecorderUid.SHELL, BatteryUseCollector.recorderOf(raw, BatteryUseCollector.Fetched(raw, null)))
        assertEquals(RecorderUid.UNKNOWN, BatteryUseCollector.recorderOf(raw, BatteryUseCollector.Fetched(raw, null, isShizukuMode = true)))
    }
}
