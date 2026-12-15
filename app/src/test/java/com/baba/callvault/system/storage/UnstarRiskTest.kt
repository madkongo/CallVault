/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.storage.UnstarRisk.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        RecordingEntry(n, "content://dev/$n", null, size, null, ago(ageDays), origin = RecordingOrigin.RECORDED)

    private fun judge(
        ageDays: Double, r: UnstarRisk.Rules, n: String = name, started: Long? = ago(ageDays), rowDates: List<Long> = listOf(ago(ageDays)),
        catalogue: List<RecordingEntry>? = listOf(entry(n)), starred: Set<String> = emptySet(), sweepAt: Long = now,
    ) = UnstarRisk.judge(n, started, rowDates, catalogue, starred, r, sweepAt, now)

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
        assertEquals(90L, v.ageDays) // today's age, although judging looks a week ahead
        assertEquals(true, v.localMode)
    }

    // ---- the H1 regression: the sync sweep uploads it, then retention deletes both copies

    @Test fun `Both mode, no Drive copy yet, 90 days old, device period 30 asks, because sync then retention deletes both`() {
        val v = judge(90.0, rules(local = 30, target = StorageTarget.BOTH))
        assertEquals(Kind.ASK, v.kind)
        assertEquals(30, v.devicePeriodDays)
    }

    // ---- target x period

    @Test fun `every active period is judged whatever the storage target`() {
        for (target in StorageTarget.entries) {
            assertEquals(Kind.ASK, judge(90.0, rules(local = 30, target = target)).kind)
            assertEquals(Kind.ASK, judge(90.0, rules(drive = 30, target = target)).kind)
        }
    }

    @Test fun `moved from DRIVE to LOCAL with a Drive-only row and a 365-day Drive period, a 400-day call asks`() {
        val v = judge(400.0, rules(local = 0, drive = 365, target = StorageTarget.LOCAL))
        assertEquals(Kind.ASK, v.kind)
        assertEquals(365, v.drivePeriodDays)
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

    // ---- judged over the next week of clean-ups

    @Test fun `29 and a half days old, 30-day period, sweep in 12 hours asks`() =
        assertEquals(Kind.ASK, judge(29.5, rules(local = 30), sweepAt = now + 12 * hour).kind)

    @Test fun `a call two days short of the period asks, it would be deleted within the week`() =
        assertEquals(Kind.ASK, judge(28.0, rules(local = 30)).kind)

    @Test fun `a call eight days short of the period is safe`() =
        assertEquals(Kind.SAFE, judge(22.0, rules(local = 30)).kind)

    @Test fun `the week starts at the next scheduled run`() {
        assertEquals(Kind.SAFE, judge(22.0, rules(local = 30), sweepAt = now + 12 * hour).kind)
        assertEquals(Kind.ASK, judge(23.0, rules(local = 30), sweepAt = now + 12 * hour).kind)
    }

    // ---- the date: call start from the name, else the oldest row date

    @Test fun `a name-parsed start older than the row date is judged by the start`() =
        assertEquals(Kind.ASK, judge(1.0, rules(local = 30), started = ago(90.0), rowDates = listOf(ago(1.0))).kind)

    @Test fun `a clock moved back, file date older than the call start, is judged by the older date`() =
        assertEquals(Kind.ASK, judge(1.0, rules(local = 30), started = ago(1.0), rowDates = listOf(ago(90.0))).kind)

    @Test fun `a FAT 1980 file date is the oldest date and asks`() =
        assertEquals(Kind.ASK, judge(1.0, rules(local = 30), started = ago(1.0), rowDates = listOf(315_532_800_000L)).kind)

    @Test fun `a timezone-shifted parse later than the row date is judged by the row date`() {
        val r = rules(local = 36)
        assertEquals(Kind.SAFE, judge(28.5, r, started = ago(28.5), rowDates = emptyList()).kind)
        assertEquals(Kind.ASK, judge(28.5, r, started = ago(28.5), rowDates = listOf(ago(29.5))).kind)
    }

    @Test fun `no parsable start falls back to the oldest row date`() =
        assertEquals(Kind.ASK, judge(1.0, rules(local = 30), started = null, rowDates = listOf(ago(1.0), ago(90.0), 0L)).kind)

    @Test fun `an unknown date under an active period is unknown`() {
        assertEquals(Kind.UNKNOWN, judge(1.0, rules(local = 30), started = null, rowDates = listOf(0L)).kind)
        assertEquals(Kind.UNKNOWN, judge(1.0, rules(local = 30), started = null, rowDates = emptyList()).kind)
    }

    @Test fun `an unknown date under only a Drive period in LOCAL mode is unknown, every period is judged`() =
        assertEquals(Kind.UNKNOWN, judge(1.0, rules(drive = 30, target = StorageTarget.LOCAL), started = null, rowDates = emptyList()).kind)

    // ---- imports, strangers, merges

    @Test fun `an import is never deleted by age or cap`() =
        assertEquals(Kind.SAFE, judge(90.0, rules(local = 30, cap = 1L), n = importName, catalogue = listOf(entry(importName))).kind)

    @Test fun `a file CallVault did not write is never deleted`() =
        assertEquals(Kind.SAFE, judge(90.0, rules(local = 30, cap = 1L), n = strangerName, started = null, catalogue = listOf(entry(strangerName).copy(origin = RecordingOrigin.FOUND))).kind)

    @Test fun `a found file with a CallVault name asks, the drain may upgrade it before the sweep (BabApps #157, L1)`() =
        assertEquals(Kind.ASK, judge(90.0, rules(local = 30), catalogue = listOf(entry().copy(origin = RecordingOrigin.FOUND))).kind)

    @Test fun `a name with no catalogue row asks by name, because a row made later could be swept (BabApps #157)`() =
        assertEquals(Kind.ASK, judge(90.0, rules(local = 30), catalogue = emptyList()).kind)

    @Test fun `a name that is not CallVault's with no row stays safe`() =
        assertEquals(Kind.SAFE, judge(90.0, rules(local = 30), n = strangerName, started = null, catalogue = emptyList()).kind)

    @Test fun `a FOUND row asks by name too, because the drain can upgrade it later (L1)`() =
        assertEquals(Kind.ASK, judge(90.0, rules(local = 30), catalogue = listOf(entry().copy(origin = RecordingOrigin.FOUND))).kind)

    @Test fun `a DRIVE_SEEN row asks by name too (L4)`() =
        assertEquals(Kind.ASK, judge(90.0, rules(local = 30), catalogue = listOf(entry().copy(origin = RecordingOrigin.DRIVE_SEEN))).kind)

    @Test fun `a FOUND row whose name no template fits stays safe to unstar (L1)`() =
        assertEquals(Kind.SAFE, judge(90.0, rules(local = 30), n = strangerName, catalogue = listOf(entry(strangerName).copy(origin = RecordingOrigin.FOUND))).kind)

    @Test fun `an UNKNOWN row asks by name, because the drain can upgrade it to a swept origin (BabApps #157)`() =
        assertEquals(Kind.ASK, judge(90.0, rules(local = 30), catalogue = listOf(entry().copy(origin = RecordingOrigin.UNKNOWN))).kind)

    @Test fun `a LEGACY row with a name only a custom template fits asks by name, because an own writer can upgrade it later (LOW-4)`() {
        val custom = "{contact_name}_{day-}_{time-}"
        val customName = "Dana_2026-08-04_10-10-10.ogg"
        val legacy = entry(customName).copy(origin = RecordingOrigin.LEGACY)
        val v = judge(90.0, UnstarRisk.Rules(30, 0, 0L, StorageTarget.LOCAL, custom, emptySet()), n = customName, catalogue = listOf(legacy))
        assertEquals(Kind.ASK, v.kind)
    }

    @Test fun `a LEGACY row whose name no template fits stays safe to unstar (LOW-4)`() =
        assertEquals(Kind.SAFE, judge(90.0, rules(local = 30), n = strangerName, catalogue = listOf(entry(strangerName).copy(origin = RecordingOrigin.LEGACY))).kind)

    @Test fun `a confirmed row asks`() =
        assertEquals(Kind.ASK, judge(90.0, rules(local = 30), n = strangerName, started = ago(90.0), catalogue = listOf(entry(strangerName).copy(origin = RecordingOrigin.CONFIRMED))).kind)

    @Test fun `an unreadable catalogue still asks by name, the safe direction (BabApps #157)`() =
        assertEquals(Kind.ASK, judge(90.0, rules(local = 30), catalogue = null).kind)

    @Test fun `a merge output with any name is ours`() =
        assertEquals(Kind.ASK, judge(90.0, rules(local = 30).copy(mergedNames = setOf(strangerName)), n = strangerName).kind)

    // ---- size cap, with headroom for one more recording

    @Test fun pendingTargetCanTriggerCapWarning() {
        for (origin in listOf(RecordingOrigin.UNKNOWN, RecordingOrigin.FOUND, RecordingOrigin.DRIVE_SEEN, RecordingOrigin.LEGACY)) {
            val pending = entry().copy(origin = origin)
            val verdict = judge(90.0, rules(cap = 100L), catalogue = listOf(pending), starred = setOf(name))
            assertEquals(origin.toString(), Kind.ASK, verdict.kind)
            assertEquals(true, verdict.capApplies)
        }
    }

    @Test fun pendingCapPredictionRequiresEligibleTargetAndExcludesForeignPeers() {
        val pending = entry().copy(origin = RecordingOrigin.UNKNOWN)
        for (row in listOf(
            entry(strangerName).copy(origin = RecordingOrigin.FOUND),
            entry(importName).copy(origin = RecordingOrigin.UNKNOWN),
            pending.copy(localSizeBytes = null),
            pending.copy(localUri = null),
        )) {
            assertEquals(Kind.SAFE, judge(90.0, rules(cap = 1L), n = row.displayName, catalogue = listOf(row)).kind)
        }
        val peer = entry(second, ageDays = 1.0, size = 800L).copy(origin = RecordingOrigin.UNKNOWN)
        // The peer reserves headroom, but its bytes are not part of the owned total.
        assertEquals(Kind.SAFE, judge(90.0, rules(cap = 1_000L), catalogue = listOf(pending, peer)).kind)
    }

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

    // BabApps #599: the headroom is one more CALL, so it is the largest own call, never a file the cap neither counts nor deletes.

    @Test fun `a large file CallVault did not write is not headroom, own calls well under the limit unstar without a question (BabApps #599)`() {
        val e = entry(ageDays = 2.0, size = 100L)
        val foreign = entry(strangerName, ageDays = 3.0, size = 5_000L).copy(origin = RecordingOrigin.FOUND)
        assertEquals(Kind.SAFE, judge(2.0, rules(cap = 1_000L), catalogue = listOf(e, foreign)).kind)
    }

    @Test fun `a large import is not headroom for one more call, the limit cannot be reached so no question (BabApps #599)`() {
        val e = entry(ageDays = 2.0, size = 100L)
        val import = entry(importName, ageDays = 3.0, size = 800L).copy(origin = RecordingOrigin.IMPORTED)
        assertEquals(Kind.SAFE, judge(2.0, rules(cap = 1_000L), catalogue = listOf(e, import)).kind)
    }

    @Test fun `a pending own call the drain has not proven yet still counts as headroom, the safe direction (BabApps #599 A-5)`() {
        val e = entry(ageDays = 2.0, size = 300L)
        val pending = entry(second, ageDays = 1.0, size = 800L).copy(origin = RecordingOrigin.UNKNOWN)
        assertEquals(Kind.ASK, judge(2.0, rules(cap = 1_000L), catalogue = listOf(e, pending)).kind)
    }

    @Test fun `a corrupt negative size cannot raise the effective cap`() {
        val e = entry(ageDays = 2.0, size = -500L)
        assertEquals(Kind.SAFE, judge(2.0, rules(cap = 100L), catalogue = listOf(e)).kind)
    }

    // ---- the displayed age is today's, from the call start, else a plausible row date

    @Test fun `the age shown is from now, not from the judged moment`() =
        assertEquals(40L, judge(40.0, rules(local = 30), sweepAt = now + 12 * hour).ageDays)

    @Test fun `with no start a plausible row date gives the age`() =
        assertEquals(40L, judge(40.0, rules(local = 30), started = null, rowDates = listOf(ago(40.0))).ageDays)

    @Test fun `a FAT 1980 date is judged but never shown as an age`() {
        val v = judge(1.0, rules(local = 30), started = null, rowDates = listOf(315_532_800_000L))
        assertEquals(Kind.ASK, v.kind)
        assertNull(v.ageDays)
    }

    @Test fun `the oldest plausible row date is shown, a future one is ignored`() {
        val v = judge(1.0, rules(local = 30), started = null, rowDates = listOf(now + 5 * day, ago(90.0), 315_532_800_000L))
        assertEquals(Kind.ASK, v.kind)
        assertEquals(90L, v.ageDays)
    }

    @Test fun `a name-parsed start is shown even when the row date is implausible`() =
        assertEquals(10L, judge(10.0, rules(local = 5), started = ago(10.0), rowDates = listOf(315_532_800_000L)).ageDays)

    @Test fun `a start in the future shows as today`() =
        assertEquals(0L, judge(1.0, rules(local = 30), started = now + day, rowDates = listOf(ago(90.0))).ageDays)
}
