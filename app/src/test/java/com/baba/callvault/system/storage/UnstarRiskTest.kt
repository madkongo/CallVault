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
import com.baba.callvault.system.storage.UnstarRisk.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BabApps #426: unstarring a recording the next clean-up would delete must ask first, by the sweep's own rules, judged
 * at the sweep's time (next scheduled run + 24 h slack), with the size cap given headroom for one more call.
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

    private fun rules(
        local: Int = 0, drive: Int = 0, cap: Long = 0L, target: StorageTarget = StorageTarget.LOCAL,
    ) = UnstarRisk.Rules(local, drive, cap, target, template, emptySet())

    private fun entry(
        displayName: String = name, ageDays: Double = 90.0, local: Boolean = true, drive: Boolean = false,
        size: Long = 100L, driveSize: Long? = null, modified: Long = now - (ageDays * day).toLong(),
    ) = RecordingEntry(
        displayName = displayName,
        localUri = if (local) "content://dev/$displayName" else null,
        driveUri = if (drive) "content://drive/$displayName" else null,
        localSizeBytes = if (local) size else null,
        driveSizeBytes = if (drive) driveSize else null,
        lastModified = modified,
    )

    private fun verdict(
        e: RecordingEntry, r: UnstarRisk.Rules, others: List<RecordingEntry> = emptyList(), starred: Set<String> = emptySet(),
        mirror: UnstarRisk.Mirror = UnstarRisk.Mirror(), sweepAt: Long = now,
    ) = UnstarRisk.forCatalogued(e.displayName, listOf(e) + others, starred, r, sweepAt, mirror)

    // ---- off / inside / past

    @Test fun `clean-up and cap both off, unstar at once`() =
        assertEquals(Verdict.SAFE, verdict(entry(ageDays = 900.0), rules()))

    @Test fun `inside the device period, unstar at once`() =
        assertEquals(Verdict.SAFE, verdict(entry(ageDays = 10.0), rules(local = 30)))

    @Test fun `past the device period of a device-only recording is the last copy`() =
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, verdict(entry(ageDays = 90.0), rules(local = 30)))

    // ---- H1: judged at the sweep's time plus a day of slack

    @Test fun `29 and a half days old, 30-day period, sweep in 12 hours asks`() =
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, verdict(entry(ageDays = 29.5), rules(local = 30), sweepAt = now + 12 * hour))

    @Test fun `28 days old, 30-day period, sweep in 12 hours is safe`() =
        assertEquals(Verdict.SAFE, verdict(entry(ageDays = 28.0), rules(local = 30), sweepAt = now + 12 * hour))

    @Test fun `the slack is exactly one day past the sweep`() {
        // 30 days minus the 12 h to the sweep minus the 24 h slack is the youngest age that is asked about.
        val justPast = 30.0 - 36.0 / 24.0 + 0.01
        val justInside = 30.0 - 36.0 / 24.0 - 0.01
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, verdict(entry(ageDays = justPast), rules(local = 30), sweepAt = now + 12 * hour))
        assertEquals(Verdict.SAFE, verdict(entry(ageDays = justInside), rules(local = 30), sweepAt = now + 12 * hour))
    }

    // ---- Drive period, other copies

    @Test fun `past the Drive period only, a Drive-only copy is the last copy`() =
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, verdict(entry(local = false, drive = true), rules(drive = 30)))

    @Test fun `Drive period does not touch a device-only copy`() =
        assertEquals(Verdict.SAFE, verdict(entry(local = true, drive = false), rules(drive = 30)))

    @Test fun `only the Drive copy expiring, with a device copy staying, is a Drive-copy removal`() =
        assertEquals(Verdict.WOULD_REMOVE_DRIVE_COPY, verdict(entry(drive = true, driveSize = 100L), rules(drive = 30)))

    @Test fun `the device copy expiring with a live Drive copy is a device-copy removal`() =
        assertEquals(Verdict.WOULD_REMOVE_DEVICE_COPY,
            verdict(entry(drive = true, driveSize = 100L), rules(local = 30, drive = 400, target = StorageTarget.BOTH)))

    @Test fun `both copies expiring is the last copy`() =
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY,
            verdict(entry(drive = true, driveSize = 100L), rules(local = 30, drive = 30, target = StorageTarget.BOTH)))

    // ---- imports, strangers, merges

    @Test fun `an import is never deleted by age or cap`() =
        assertEquals(Verdict.SAFE, verdict(entry(displayName = importName), rules(local = 30, cap = 1L)))

    @Test fun `a file CallVault did not write is never deleted`() =
        assertEquals(Verdict.SAFE, verdict(entry(displayName = strangerName), rules(local = 30, cap = 1L)))

    @Test fun `a merge output with any name is ours`() {
        val r = rules(local = 30).copy(mergedNames = setOf(strangerName))
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, verdict(entry(displayName = strangerName), r))
    }

    // ---- size cap, with headroom for one more recording

    @Test fun `the size cap picking it asks, even inside every period`() {
        val e = entry(ageDays = 1.0, size = 600L)
        val other = entry(displayName = second, ageDays = 0.0, size = 600L)
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, verdict(e, rules(cap = 700L), listOf(other)))
    }

    @Test fun `the cap picking another recording does not ask`() {
        val e = entry(ageDays = 0.0, size = 100L)
        val older = entry(displayName = second, ageDays = 5.0, size = 600L)
        assertEquals(Verdict.SAFE, verdict(e, rules(cap = 700L), listOf(older)))
    }

    @Test fun `without headroom the library is under the cap, with the largest recording it is not`() {
        // Total 1200 is under the 1300 cap, so today's sweep takes nothing; one more 600-byte call would put it over.
        val e = entry(ageDays = 2.0, size = 600L)
        val other = entry(displayName = second, ageDays = 1.0, size = 600L)
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, verdict(e, rules(cap = 1300L), listOf(other)))
    }

    @Test fun `plenty of room under the cap beyond the largest recording is safe`() {
        val e = entry(ageDays = 2.0, size = 100L)
        val other = entry(displayName = second, ageDays = 1.0, size = 100L)
        assertEquals(Verdict.SAFE, verdict(e, rules(cap = 1000L), listOf(other)))
    }

    @Test fun `other starred recordings still protect themselves from the cap`() {
        val e = entry(ageDays = 1.0, size = 600L)
        val other = entry(displayName = second, ageDays = 0.0, size = 600L)
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, verdict(e, rules(cap = 700L), listOf(other), starred = setOf(second)))
    }

    // ---- Both/Drive target: a device copy held back by an unproven Drive copy is still a device-copy removal

    @Test fun `Both target with an unproven Drive copy, the expired device copy is a device-copy removal`() =
        assertEquals(Verdict.WOULD_REMOVE_DEVICE_COPY,
            verdict(entry(drive = true, driveSize = null), rules(local = 30, target = StorageTarget.BOTH)))

    @Test fun `Both target with a proven Drive copy, the device period takes the device copy`() =
        assertEquals(Verdict.WOULD_REMOVE_DEVICE_COPY,
            verdict(entry(drive = true, driveSize = 100L), rules(local = 30, target = StorageTarget.BOTH)))

    @Test fun `Both target with an unproven Drive copy, the cap picking it is a device-copy removal`() =
        assertEquals(Verdict.WOULD_REMOVE_DEVICE_COPY,
            verdict(entry(ageDays = 1.0, size = 600L, drive = true, driveSize = null), rules(cap = 100L, target = StorageTarget.BOTH)))

    @Test fun `Both target with no Drive copy at all, nothing can go, so safe`() =
        assertEquals(Verdict.SAFE, verdict(entry(drive = false), rules(local = 30, target = StorageTarget.BOTH)))

    @Test fun `Both target with Drive disconnected is never told permanently delete`() {
        val none = entry(drive = false, ageDays = 90.0, size = 600L)
        val other = entry(displayName = second, ageDays = 0.0, size = 600L)
        for (target in listOf(StorageTarget.BOTH, StorageTarget.DRIVE)) {
            assertEquals(Verdict.SAFE, verdict(none, rules(local = 30, target = target)))
            assertEquals(Verdict.SAFE, verdict(none, rules(cap = 100L, target = target), listOf(other)))
        }
    }

    @Test fun `Both target, unproven Drive copy that is itself expired, only the Drive copy goes`() =
        assertEquals(Verdict.WOULD_REMOVE_DRIVE_COPY,
            verdict(entry(drive = true, driveSize = null), rules(local = 30, drive = 30, target = StorageTarget.BOTH)))

    // ---- unknowns

    @Test fun `an undated copy is never expired, like the sweep, so it is safe`() =
        assertEquals(Verdict.SAFE, verdict(entry(modified = 0L), rules(local = 30)))

    @Test fun `a recording absent from the catalogue is unknown when something is on`() =
        assertEquals(Verdict.UNKNOWN, UnstarRisk.forCatalogued(name, emptyList(), emptySet(), rules(local = 30), now))

    @Test fun `a recording absent from the catalogue needs no question when everything is off`() =
        assertEquals(Verdict.SAFE, UnstarRisk.forCatalogued(name, emptyList(), emptySet(), rules(), now))

    // ---- M1: an uncatalogued copy in the other folder, judged by ITS OWN date

    private val old = now - 90 * day
    private val young = now - 1 * day

    @Test fun `device mirror file the sweep would delete, Drive row staying, is a device-copy removal`() =
        assertEquals(Verdict.WOULD_REMOVE_DEVICE_COPY,
            verdict(entry(local = false, drive = true), rules(local = 30), mirror = UnstarRisk.Mirror(deviceModified = old)))

    @Test fun `device mirror file in Both mode is kept by the sweep, so safe`() =
        assertEquals(Verdict.SAFE,
            verdict(entry(local = false, drive = true), rules(local = 30, target = StorageTarget.BOTH), mirror = UnstarRisk.Mirror(deviceModified = old)))

    @Test fun `Drive mirror file past the Drive period, device row staying, is a Drive-copy removal`() =
        assertEquals(Verdict.WOULD_REMOVE_DRIVE_COPY,
            verdict(entry(local = true, drive = false), rules(drive = 30), mirror = UnstarRisk.Mirror(driveModified = old)))

    @Test fun `Drive mirror file with the device copy also expired is the last copy`() =
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY,
            verdict(entry(local = true, drive = false), rules(local = 30, drive = 30), mirror = UnstarRisk.Mirror(driveModified = old)))

    @Test fun `an old device mirror file is judged by its own date even when the row is young`() =
        assertEquals(Verdict.WOULD_REMOVE_DEVICE_COPY,
            verdict(entry(local = false, drive = true, ageDays = 1.0), rules(local = 30), mirror = UnstarRisk.Mirror(deviceModified = old)))

    @Test fun `a young device mirror file is safe even when the row is old`() =
        assertEquals(Verdict.SAFE,
            verdict(entry(local = false, drive = true, ageDays = 90.0), rules(local = 30), mirror = UnstarRisk.Mirror(deviceModified = young)))

    @Test fun `an old Drive mirror file is judged by its own date even when the row is young`() =
        assertEquals(Verdict.WOULD_REMOVE_DRIVE_COPY,
            verdict(entry(local = true, drive = false, ageDays = 1.0), rules(drive = 30), mirror = UnstarRisk.Mirror(driveModified = old)))

    @Test fun `an undated mirror file is never expired, like the sweep`() =
        assertEquals(Verdict.SAFE,
            verdict(entry(local = false, drive = true, ageDays = 1.0), rules(local = 30), mirror = UnstarRisk.Mirror(deviceModified = 0L)))

    // ---- worst-of, with an explicit order

    @Test fun `severity is explicit and ordered`() {
        val order = listOf(Verdict.SAFE, Verdict.UNKNOWN, Verdict.WOULD_REMOVE_DRIVE_COPY, Verdict.WOULD_REMOVE_DEVICE_COPY, Verdict.WOULD_DELETE_LAST_COPY)
        val severities = order.map { UnstarRisk.severity(it) }
        assertEquals(severities.sorted(), severities)
        assertEquals(order.size, severities.toSet().size)
    }

    @Test fun `worst of unknown and a delete is the delete, either way round`() {
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, UnstarRisk.worst(Verdict.UNKNOWN, Verdict.WOULD_DELETE_LAST_COPY))
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, UnstarRisk.worst(Verdict.WOULD_DELETE_LAST_COPY, Verdict.UNKNOWN))
        assertEquals(Verdict.UNKNOWN, UnstarRisk.worst(Verdict.SAFE, Verdict.UNKNOWN))
    }

    // ---- untracked folder files (no catalogue row)

    private fun untracked(
        rules: UnstarRisk.Rules, onDevice: Boolean = true, onDrive: Boolean = false,
        modified: Long = now - 90 * day, startedAt: Long? = now - 90 * day, n: String = name,
    ) = UnstarRisk.forUntracked(n, startedAt, modified, onDevice, onDrive, rules, now)

    @Test fun `an untracked device file past the period is the last copy in device-only mode`() =
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, untracked(rules(local = 30)))

    @Test fun `an untracked device file is kept in Both mode, so no question`() =
        assertEquals(Verdict.SAFE, untracked(rules(local = 30, target = StorageTarget.BOTH)))

    @Test fun `an untracked Drive file past the Drive period is the last copy`() =
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, untracked(rules(drive = 30), onDevice = false, onDrive = true))

    @Test fun `an untracked stranger file is never deleted`() =
        assertEquals(Verdict.SAFE, untracked(rules(local = 30), n = strangerName, startedAt = null))

    @Test fun `an untracked import is never deleted`() =
        assertEquals(Verdict.SAFE, untracked(rules(local = 30), n = importName))

    @Test fun `an untracked undated file is safe like the sweep`() =
        assertEquals(Verdict.SAFE, untracked(rules(local = 30), modified = 0L))
}
