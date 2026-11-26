/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingEntry

/**
 * Whether removing a recording's star would let the next clean-up delete it (BabApps #426).
 *
 * Starred recordings are never deleted by age or by the size cap, so removing the star is the moment a recording
 * becomes deletable, silently, at the next nightly run. The UI asks first when this says so.
 *
 * Pure, and built from the sweep's own helpers ([RetentionPolicy.cutoffFor] / [RetentionPolicy.isExpired] /
 * [RetentionPolicy.deviceCopyMayGo] / [RetentionPolicy.isOursToSweep] / [RetentionPolicy.agesOut] and
 * [StorageCapPolicy]), never a copy of their arithmetic, so the question and the sweep cannot disagree.
 *
 * The sweep's "device sizes not yet trusted" gate is deliberately ignored: it only ever delays a delete, and the
 * question must not be answered "safe" because of a temporary delay.
 */
object UnstarRisk {

    enum class Verdict {
        /** The next clean-up would keep it: unstar at once. */
        SAFE,
        /** It could not be established (undated copy, missing row, failed read): ask first, fail safe toward keeping. */
        UNKNOWN,
        /** The next clean-up would delete (a copy of) it: ask first. */
        WOULD_DELETE,
    }

    /** The clean-up settings and facts the sweep reads, as plain values. */
    data class Rules(
        val localDays: Int,
        val driveDays: Int,
        val capBytes: Long,
        val target: StorageTarget,
        val template: String,
        val mergedNames: Set<String>,
    ) {
        val isOff: Boolean get() = localDays <= 0 && driveDays <= 0 && capBytes <= 0L
    }

    /**
     * For a recording the catalogue holds. [starred] is the set as it is now (still containing [displayName] is fine);
     * the other starred recordings keep protecting themselves from the cap.
     */
    fun forCatalogued(displayName: String, catalogue: List<RecordingEntry>, starred: Set<String>, rules: Rules, now: Long): Verdict {
        if (rules.isOff) return Verdict.SAFE
        val entry = catalogue.firstOrNull { it.displayName == displayName } ?: return Verdict.UNKNOWN
        if (!RetentionPolicy.agesOut(displayName)) return Verdict.SAFE
        if (!RetentionPolicy.isOursToSweep(displayName, rules.template, rules.mergedNames)) return Verdict.SAFE
        return worst(ageVerdict(entry, rules, now), capVerdict(entry, catalogue, starred - displayName, rules))
    }

    /**
     * For a file found in a folder with no catalogue row, which the sweep's untracked pass would take: only names
     * [RetentionPolicy.isEligible] accepts, a device file only in device-only mode, a Drive file by the Drive period.
     */
    fun forUntracked(
        displayName: String, startedAtMillis: Long?, lastModified: Long, onDevice: Boolean, onDrive: Boolean, rules: Rules, now: Long,
    ): Verdict {
        if (rules.isOff) return Verdict.SAFE
        if (!RetentionPolicy.isEligible(displayName, startedAtMillis, rules.template)) return Verdict.SAFE
        val device = if (onDevice && rules.target == StorageTarget.LOCAL) copyVerdict(lastModified, RetentionPolicy.cutoffFor(rules.localDays, now)) else Verdict.SAFE
        val drive = if (onDrive) copyVerdict(lastModified, RetentionPolicy.cutoffFor(rules.driveDays, now)) else Verdict.SAFE
        return worst(device, drive)
    }

    private fun ageVerdict(entry: RecordingEntry, rules: Rules, now: Long): Verdict {
        val device = if (entry.localUri != null && RetentionPolicy.deviceCopyMayGo(rules.target, entry)) {
            copyVerdict(entry.lastModified, RetentionPolicy.cutoffFor(rules.localDays, now))
        } else Verdict.SAFE
        val drive = if (entry.driveUri != null) {
            copyVerdict(entry.lastModified, RetentionPolicy.cutoffFor(rules.driveDays, now))
        } else Verdict.SAFE
        return worst(device, drive)
    }

    /** One copy against one cutoff: no cutoff keeps it; an undated copy cannot be judged. */
    private fun copyVerdict(lastModified: Long, cutoff: Long?): Verdict = when {
        cutoff == null -> Verdict.SAFE
        lastModified <= 0L -> Verdict.UNKNOWN
        RetentionPolicy.isExpired(lastModified, cutoff) -> Verdict.WOULD_DELETE
        else -> Verdict.SAFE
    }

    private fun capVerdict(entry: RecordingEntry, catalogue: List<RecordingEntry>, starredAfter: Set<String>, rules: Rules): Verdict {
        if (rules.capBytes <= 0L) return Verdict.SAFE
        val candidates = catalogue.mapNotNull {
            StorageCapPolicy.candidateFor(it, it.displayName in starredAfter, rules.target, rules.template, rules.mergedNames)
        }
        val picked = StorageCapPolicy.selectForEviction(candidates, rules.capBytes)
        return if (entry.displayName in picked) Verdict.WOULD_DELETE else Verdict.SAFE
    }

    private fun worst(a: Verdict, b: Verdict): Verdict = maxOf(a, b)
}
