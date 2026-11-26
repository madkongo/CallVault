/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.storage.UnstarRisk.Kind
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BabApps #426 (round 4 redesign): the check reads SETTINGS and the call's date, never copy state. It asks when any
 * active period for the storage target is passed by the call's date, or the cap would pick it.
 */
class UnstarRiskTest {

    private val day = 24L * 60L * 60L * 1000L
    private val hour = 60L * 60L * 1000L
    private val now = 1_754_300_000_000L
    private val name = "20260804_101010.123+0300_in_5551234.ogg"
    private val second = "20260805_101010.123+0300_in_5559999.ogg"
    private val importName = "20260804_101010.123+0300_import_Standup.m4a"
    private val strangerName = "my favourite album.mp3"
    private val template = AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE

    private fun ago(days: Double) = now - (days * day).toLong()

    private fun rules(local: Int = 0, drive: Int = 0, cap: Long = 0L, target: StorageTarget = StorageTarget.LOCAL) =
        UnstarRisk.Rules(local, drive, cap, target, template, emptySet())

    private fun entry(n: String = name, ageDays: Double = 90.0, size: Long = 100L) =
        RecordingEntry(n, "content://dev/$n", null, size, null, ago(ageDays))

    private fun judge(
        ageDays: Double, r: UnstarRisk.Rules, n: String = name, started: Long? = ago(ageDays), rowDates: List<Long> = listOf(ago(ageDays)),
        catalogue: List<RecordingEntry>? = emptyList(), starred: Set<String> = emptySet(), sweepAt: Long = now,
    ) = UnstarRisk.judge(n, started, rowDates, catalogue, starred, r, sweepAt)

    // ---- off / inside / past

    @Test fun `clean-up and cap both off, unstar at once`() =
        assertEquals(UnstarRisk.Verdict.SAFE, judge(900.0, rules()))

    @Test fun `inside the period is safe`() = assertEquals(Kind.SAFE, judge(10.0, rules(local = 30)).kind)

    @Test fun `past the period asks and carries what applies`() {
        val v = judge(90.0, rules(local = 30))
        assertEquals(Kind.ASK, v.kind)
        assertEquals(30, v.devicePeriodDays)
        assertEquals(0, v.drivePeriodDays)
        assertEquals(false, v.capApplies)
        assertEquals(90L, v.ageDays)
    }

    // ---- the H1 regression: the sync sweep uploads it, then retention deletes both copies

    @Test fun `Both mode, no Drive copy yet, 90 days old, device period 30 asks, because sync then retention deletes both`() {
        val v = judge(90.0, rules(local = 30, target = StorageTarget.BOTH))
        assertEquals(Kind.ASK, v.kind)
        assertEquals(30, v.devicePeriodDays)
    }

    // ---- target x period

    @Test fun `LOCAL asks on the device period only`() {
        assertEquals(Kind.ASK, judge(90.0, rules(local = 30, target = StorageTarget.LOCAL)).kind)
        assertEquals(Kind.SAFE, judge(90.0, rules(drive = 30, target = StorageTarget.LOCAL)).kind)
    }

    @Test fun `DRIVE asks on the Drive period only`() {
        assertEquals(Kind.ASK, judge(90.0, rules(drive = 30, target = StorageTarget.DRIVE)).kind)
        assertEquals(Kind.SAFE, judge(90.0, rules(local = 30, target = StorageTarget.DRIVE)).kind)
    }

    @Test fun `BOTH asks on either period, and carries each that is passed`() {
        val dev = judge(90.0, rules(local = 30, target = StorageTarget.BOTH))
        assertEquals(30 to 0, dev.devicePeriodDays to dev.drivePeriodDays)
        val drv = judge(90.0, rules(drive = 60, target = StorageTarget.BOTH))
        assertEquals(0 to 60, drv.devicePeriodDays to drv.drivePeriodDays)
        val both = judge(90.0, rules(local = 30, drive = 60, target = StorageTarget.BOTH))
        assertEquals(30 to 60, both.devicePeriodDays to both.drivePeriodDays)
    }

    @Test fun `only the periods that are passed are carried`() {
        val v = judge(45.0, rules(local = 30, drive = 60, target = StorageTarget.BOTH))
        assertEquals(30 to 0, v.devicePeriodDays to v.drivePeriodDays)
    }

    // ---- judged at the sweep's time plus a day

    @Test fun `29 and a half days old, 30-day period, sweep in 12 hours asks`() =
        assertEquals(Kind.ASK, judge(29.5, rules(local = 30), sweepAt = now + 12 * hour).kind)

    @Test fun `28 days old, 30-day period, sweep in 12 hours is safe`() =
        assertEquals(Kind.SAFE, judge(28.0, rules(local = 30), sweepAt = now + 12 * hour).kind)

    // ---- the date: call start from the name, else the oldest row date

    @Test fun `a name-parsed start older than the row date is judged by the start`() =
        assertEquals(Kind.ASK, judge(1.0, rules(local = 30), started = ago(90.0), rowDates = listOf(ago(1.0))).kind)

    @Test fun `a young start with an old row date is judged by the start`() =
        assertEquals(Kind.SAFE, judge(90.0, rules(local = 30), started = ago(1.0), rowDates = listOf(ago(90.0))).kind)

    @Test fun `no parsable start falls back to the oldest row date`() =
        assertEquals(Kind.ASK, judge(1.0, rules(local = 30), started = null, rowDates = listOf(ago(1.0), ago(90.0), 0L)).kind)

    @Test fun `an unknown date under an active period is unknown`() {
        assertEquals(Kind.UNKNOWN, judge(1.0, rules(local = 30), started = null, rowDates = listOf(0L)).kind)
        assertEquals(Kind.UNKNOWN, judge(1.0, rules(local = 30), started = null, rowDates = emptyList()).kind)
    }

    @Test fun `an unknown date matters only for a period that applies to the target`() =
        assertEquals(Kind.SAFE, judge(1.0, rules(drive = 30, target = StorageTarget.LOCAL), started = null, rowDates = emptyList()).kind)

    // ---- imports, strangers, merges

    @Test fun `an import is never deleted by age or cap`() =
        assertEquals(Kind.SAFE, judge(90.0, rules(local = 30, cap = 1L), n = importName, catalogue = listOf(entry(importName))).kind)

    @Test fun `a file CallVault did not write is never deleted`() =
        assertEquals(Kind.SAFE, judge(90.0, rules(local = 30, cap = 1L), n = strangerName, started = null, catalogue = listOf(entry(strangerName))).kind)

    @Test fun `a merge output with any name is ours`() =
        assertEquals(Kind.ASK, judge(90.0, rules(local = 30).copy(mergedNames = setOf(strangerName)), n = strangerName).kind)

    // ---- size cap, with headroom for one more recording

    @Test fun `the size cap picking it asks, even inside every period`() {
        val e = entry(ageDays = 1.0, size = 600L)
        val other = entry(second, ageDays = 0.0, size = 600L)
        val v = judge(1.0, rules(cap = 700L), catalogue = listOf(e, other))
        assertEquals(Kind.ASK, v.kind)
        assertEquals(true, v.capApplies)
    }

    @Test fun `the cap picking another recording does not ask`() {
        val e = entry(ageDays = 0.0, size = 100L)
        val older = entry(second, ageDays = 5.0, size = 600L)
        assertEquals(Kind.SAFE, judge(0.0, rules(cap = 700L), catalogue = listOf(e, older)).kind)
    }

    @Test fun `under the cap now but not with one more large recording asks`() {
        val e = entry(ageDays = 2.0, size = 600L)
        val other = entry(second, ageDays = 1.0, size = 600L)
        assertEquals(Kind.ASK, judge(2.0, rules(cap = 1300L), catalogue = listOf(e, other)).kind)
    }

    @Test fun `plenty of room under the cap is safe`() {
        val e = entry(ageDays = 2.0, size = 100L)
        val other = entry(second, ageDays = 1.0, size = 100L)
        assertEquals(Kind.SAFE, judge(2.0, rules(cap = 1000L), catalogue = listOf(e, other)).kind)
    }

    @Test fun `other starred recordings still protect themselves from the cap`() {
        val e = entry(ageDays = 1.0, size = 600L)
        val other = entry(second, ageDays = 0.0, size = 600L)
        assertEquals(Kind.ASK, judge(1.0, rules(cap = 700L), catalogue = listOf(e, other), starred = setOf(second)).kind)
    }

    @Test fun `the cap asks in Both mode even without a proven Drive copy`() =
        assertEquals(Kind.ASK, judge(1.0, rules(cap = 100L, target = StorageTarget.BOTH), catalogue = listOf(entry(ageDays = 1.0, size = 600L))).kind)

    @Test fun `an unreadable catalogue with the cap on is unknown, unless the age already asks`() {
        assertEquals(Kind.UNKNOWN, judge(1.0, rules(cap = 100L), catalogue = null).kind)
        assertEquals(Kind.ASK, judge(90.0, rules(local = 30, cap = 100L), catalogue = null).kind)
    }

    @Test fun `an unknown date does not hide a cap pick`() {
        val e = entry(ageDays = 1.0, size = 600L)
        val v = judge(1.0, rules(local = 30, cap = 100L), started = null, rowDates = listOf(0L), catalogue = listOf(e))
        assertEquals(Kind.ASK, v.kind)
        assertEquals(true, v.capApplies)
    }
}
