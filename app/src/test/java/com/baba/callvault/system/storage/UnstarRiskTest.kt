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

/** BabApps #426: unstarring a recording the next clean-up would delete must ask first, by the sweep's own rules. */
class UnstarRiskTest {

    private val day = 24L * 60L * 60L * 1000L
    private val now = 1_754_300_000_000L
    private val name = "20260804_101010.123+0300_in_5551234.ogg"
    private val importName = "20260804_101010.123+0300_import_Standup.m4a"
    private val strangerName = "my favourite album.mp3"
    private val template = AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE

    private fun rules(
        local: Int = 0, drive: Int = 0, cap: Long = 0L, target: StorageTarget = StorageTarget.LOCAL,
    ) = UnstarRisk.Rules(local, drive, cap, target, template, emptySet())

    private fun entry(
        displayName: String = name, ageDays: Long = 90, local: Boolean = true, drive: Boolean = false,
        size: Long = 100L, driveSize: Long? = null, modified: Long = now - ageDays * day,
    ) = RecordingEntry(
        displayName = displayName,
        localUri = if (local) "content://dev/$displayName" else null,
        driveUri = if (drive) "content://drive/$displayName" else null,
        localSizeBytes = if (local) size else null,
        driveSizeBytes = if (drive) driveSize else null,
        lastModified = modified,
    )

    private fun verdict(e: RecordingEntry, r: UnstarRisk.Rules, others: List<RecordingEntry> = emptyList(), starred: Set<String> = emptySet()) =
        UnstarRisk.forCatalogued(e.displayName, listOf(e) + others, starred, r, now)

    @Test fun `clean-up and cap both off, unstar at once`() =
        assertEquals(Verdict.SAFE, verdict(entry(ageDays = 900), rules()))

    @Test fun `inside the device period, unstar at once`() =
        assertEquals(Verdict.SAFE, verdict(entry(ageDays = 10), rules(local = 30)))

    @Test fun `past the device period asks`() =
        assertEquals(Verdict.WOULD_DELETE, verdict(entry(ageDays = 90), rules(local = 30)))

    @Test fun `exactly on the boundary is not expired, like the sweep`() =
        assertEquals(Verdict.SAFE, verdict(entry(ageDays = 30), rules(local = 30)))

    @Test fun `past the Drive period only asks for a Drive copy`() =
        assertEquals(Verdict.WOULD_DELETE, verdict(entry(local = false, drive = true), rules(drive = 30)))

    @Test fun `Drive period does not touch a device-only copy`() =
        assertEquals(Verdict.SAFE, verdict(entry(local = true, drive = false), rules(drive = 30)))

    @Test fun `an import is never deleted by age or cap`() {
        val e = entry(displayName = importName)
        assertEquals(Verdict.SAFE, verdict(e, rules(local = 30, cap = 1L)))
    }

    @Test fun `a file CallVault did not write is never deleted`() {
        val e = entry(displayName = strangerName)
        assertEquals(Verdict.SAFE, verdict(e, rules(local = 30, cap = 1L)))
    }

    @Test fun `a merge output with any name is ours`() {
        val e = entry(displayName = strangerName)
        val r = rules(local = 30).copy(mergedNames = setOf(strangerName))
        assertEquals(Verdict.WOULD_DELETE, verdict(e, r))
    }

    @Test fun `the size cap picking it asks, even inside every period`() {
        val e = entry(ageDays = 1, size = 600L)
        val other = entry(displayName = "20260805_101010.123+0300_in_5559999.ogg", ageDays = 0, size = 600L)
        // Oldest goes first, so unstarring the older one makes it the pick.
        assertEquals(Verdict.WOULD_DELETE, verdict(e, rules(cap = 700L), listOf(other)))
    }

    @Test fun `the cap picking another recording does not ask`() {
        val e = entry(ageDays = 0, size = 600L)
        val older = entry(displayName = "20260801_101010.123+0300_in_5559999.ogg", ageDays = 5, size = 600L)
        assertEquals(Verdict.SAFE, verdict(e, rules(cap = 700L), listOf(older)))
    }

    @Test fun `other starred recordings still protect themselves from the cap`() {
        val e = entry(ageDays = 1, size = 600L)
        val other = entry(displayName = "20260805_101010.123+0300_in_5559999.ogg", ageDays = 0, size = 600L)
        assertEquals(Verdict.WOULD_DELETE, verdict(e, rules(cap = 700L), listOf(other), starred = setOf(other.displayName)))
    }

    @Test fun `Both target with no proven Drive copy, the device period cannot take it`() {
        val e = entry(drive = true, driveSize = null)
        assertEquals(Verdict.SAFE, verdict(e, rules(local = 30, target = StorageTarget.BOTH)))
    }

    @Test fun `Both target with a proven Drive copy, the device period takes the device copy`() {
        val e = entry(drive = true, driveSize = 100L)
        assertEquals(Verdict.WOULD_DELETE, verdict(e, rules(local = 30, target = StorageTarget.BOTH)))
    }

    @Test fun `Both target with no proven Drive copy, the cap cannot take it either`() {
        val e = entry(ageDays = 1, size = 600L, drive = true, driveSize = null)
        assertEquals(Verdict.SAFE, verdict(e, rules(cap = 100L, target = StorageTarget.BOTH)))
    }

    @Test fun `an unknown date under an active period fails safe toward asking`() =
        assertEquals(Verdict.UNKNOWN, verdict(entry(modified = 0L), rules(local = 30)))

    @Test fun `an unknown date with no period or cap needs no question`() =
        assertEquals(Verdict.SAFE, verdict(entry(modified = 0L), rules()))

    @Test fun `a recording absent from the catalogue is unknown when something is on`() =
        assertEquals(Verdict.UNKNOWN, UnstarRisk.forCatalogued(name, emptyList(), emptySet(), rules(local = 30), now))

    @Test fun `a recording absent from the catalogue needs no question when everything is off`() =
        assertEquals(Verdict.SAFE, UnstarRisk.forCatalogued(name, emptyList(), emptySet(), rules(), now))

    // ---- untracked folder files (no catalogue row)

    private fun untracked(rules: UnstarRisk.Rules, onDevice: Boolean = true, onDrive: Boolean = false,
                          modified: Long = now - 90 * day, startedAt: Long? = now - 90 * day, n: String = name) =
        UnstarRisk.forUntracked(n, startedAt, modified, onDevice, onDrive, rules, now)

    @Test fun `an untracked device file past the period asks in device-only mode`() =
        assertEquals(Verdict.WOULD_DELETE, untracked(rules(local = 30)))

    @Test fun `an untracked device file is kept in Both mode, so no question`() =
        assertEquals(Verdict.SAFE, untracked(rules(local = 30, target = StorageTarget.BOTH)))

    @Test fun `an untracked Drive file past the Drive period asks`() =
        assertEquals(Verdict.WOULD_DELETE, untracked(rules(drive = 30), onDevice = false, onDrive = true))

    @Test fun `an untracked stranger file is never deleted`() =
        assertEquals(Verdict.SAFE, untracked(rules(local = 30), n = strangerName, startedAt = null))

    @Test fun `an untracked import is never deleted`() =
        assertEquals(Verdict.SAFE, untracked(rules(local = 30), n = importName))

    @Test fun `an untracked file with an unknown date asks when a period is on`() =
        assertEquals(Verdict.UNKNOWN, untracked(rules(local = 30), modified = 0L))
}
