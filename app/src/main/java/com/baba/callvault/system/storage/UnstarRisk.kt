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
 * [RetentionPolicy.deviceCopyMayGo] / [RetentionPolicy.isOursToSweep] / [RetentionPolicy.agesOut] /
 * [RetentionPolicy.isEligible] and [StorageCapPolicy]), never a copy of their arithmetic.
 *
 * **When it judges.** Not at the tap: the sweep runs at the next scheduled time, and WorkManager may run it later.
 * Age is judged at `sweepAt + [SWEEP_SLACK_MS]` (the next scheduled run plus a day). Asking a day early is the
 * intended safe direction.
 *
 * **Size cap headroom.** One more call may land before the sweep, so the cap is judged with the library as big as
 * it could become: the cap is lowered by the size of the largest single recording in the catalogue. The cap check
 * also runs on the full catalogue, before the age pass, so it may ask about a recording the age pass would have
 * removed first (and so spared the cap). Over-asking is intended.
 *
 * **Undated copies** are never expired ([RetentionPolicy.isExpired]) and so are safe here, exactly as in the sweep.
 * [Verdict.UNKNOWN] is only for data the sweep itself would need and we do not have (a missing catalogue row, an
 * unreadable catalogue or folder, a failed read).
 *
 * The sweep's "device sizes not yet trusted" gate is deliberately ignored: it only ever delays a delete.
 */
object UnstarRisk {

    /** Slack after the scheduled run: WorkManager may run the periodic job later than its anchor. */
    const val SWEEP_SLACK_MS = 24L * 60L * 60L * 1000L

    enum class Verdict {
        /** The next clean-up would keep it: unstar at once. */
        SAFE,
        /** It could not be established: ask, failing safe toward keeping. */
        UNKNOWN,
        /** Only the Drive copy would go; a copy stays on this phone. */
        WOULD_REMOVE_DRIVE_COPY,
        /** Only the device copy would go; a Drive copy stays. */
        WOULD_REMOVE_DEVICE_COPY,
        /** No copy would remain: the recording is permanently deleted. */
        WOULD_DELETE_LAST_COPY,
    }

    /** How serious a verdict is, stated outright rather than read off the enum's declaration order. */
    fun severity(verdict: Verdict): Int = when (verdict) {
        Verdict.SAFE -> 0
        Verdict.UNKNOWN -> 1
        Verdict.WOULD_REMOVE_DRIVE_COPY -> 2
        Verdict.WOULD_REMOVE_DEVICE_COPY -> 3
        Verdict.WOULD_DELETE_LAST_COPY -> 4
    }

    fun worst(a: Verdict, b: Verdict): Verdict = if (severity(b) > severity(a)) b else a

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

    /** Copies of a catalogued recording that sit in a folder with no catalogue URI for them (found by the folder listing). */
    data class Mirror(val deviceModified: Long? = null, val driveModified: Long? = null) {
        val device: Boolean get() = deviceModified != null
        val drive: Boolean get() = driveModified != null
    }

    /** Whether the sweep could ever delete [displayName] automatically (not an import, and a name CallVault wrote). */
    fun isSweepable(displayName: String, rules: Rules): Boolean =
        RetentionPolicy.agesOut(displayName) && RetentionPolicy.isOursToSweep(displayName, rules.template, rules.mergedNames)

    /**
     * For a recording the catalogue holds. [starred] may still contain [displayName]; the others keep protecting
     * themselves from the cap. [sweepAt] is the next scheduled run (see [RetentionScheduler.nextRunMillis]).
     */
    fun forCatalogued(
        displayName: String, catalogue: List<RecordingEntry>, starred: Set<String>, rules: Rules, sweepAt: Long,
        mirror: Mirror = Mirror(),
    ): Verdict {
        if (rules.isOff) return Verdict.SAFE
        val entry = catalogue.firstOrNull { it.displayName == displayName } ?: return Verdict.UNKNOWN
        if (!isSweepable(displayName, rules)) return Verdict.SAFE
        val judgeAt = sweepAt + SWEEP_SLACK_MS
        val localCutoff = RetentionPolicy.cutoffFor(rules.localDays, judgeAt)
        val driveCutoff = RetentionPolicy.cutoffFor(rules.driveDays, judgeAt)
        val ts = entry.lastModified
        val deviceRow = entry.localUri != null
        val driveRow = entry.driveUri != null
        val hasDrive = driveRow || mirror.drive
        // A mirror copy is an untracked file: the sweep judges it by its own date, not the row's.
        val driveGoes = (driveRow && RetentionPolicy.isExpired(ts, driveCutoff)) ||
            (mirror.driveModified != null && RetentionPolicy.isExpired(mirror.driveModified, driveCutoff))
        val deviceWanted = deviceRow && (RetentionPolicy.isExpired(ts, localCutoff) || capPicks(entry, catalogue, starred - displayName, rules))
        val deviceGoes = if (rules.target == StorageTarget.LOCAL) {
            deviceWanted || (mirror.deviceModified != null && RetentionPolicy.isExpired(mirror.deviceModified, localCutoff))
        } else {
            // Both/Drive mode: the device copy goes only once Drive holds a copy that stays, or holds a proven copy
            // (deviceCopyMayGo) the same run also removes. An unproven copy that is itself expiring does not vouch for it.
            // With no Drive copy at all nothing can go (the untracked pass keeps a device file in these modes too).
            deviceWanted && hasDrive && (!driveGoes || RetentionPolicy.deviceCopyMayGo(rules.target, entry))
        }
        return classify(deviceGoes, driveGoes, hasDevice = deviceRow || mirror.device, hasDrive = hasDrive)
    }

    /**
     * For a file found in a folder with no catalogue row, which the sweep's untracked pass would take: only names
     * [RetentionPolicy.isEligible] accepts, a device file only in device-only mode, a Drive file by the Drive period.
     */
    fun forUntracked(
        displayName: String, startedAtMillis: Long?, lastModified: Long, onDevice: Boolean, onDrive: Boolean, rules: Rules, sweepAt: Long,
    ): Verdict {
        if (rules.isOff) return Verdict.SAFE
        if (!RetentionPolicy.isEligible(displayName, startedAtMillis, rules.template)) return Verdict.SAFE
        val judgeAt = sweepAt + SWEEP_SLACK_MS
        val deviceGoes = onDevice && rules.target == StorageTarget.LOCAL &&
            RetentionPolicy.isExpired(lastModified, RetentionPolicy.cutoffFor(rules.localDays, judgeAt))
        val driveGoes = onDrive && RetentionPolicy.isExpired(lastModified, RetentionPolicy.cutoffFor(rules.driveDays, judgeAt))
        return classify(deviceGoes, driveGoes, hasDevice = onDevice, hasDrive = onDrive)
    }

    private fun classify(deviceGoes: Boolean, driveGoes: Boolean, hasDevice: Boolean, hasDrive: Boolean): Verdict {
        if (!deviceGoes && !driveGoes) return Verdict.SAFE
        val somethingStays = (hasDevice && !deviceGoes) || (hasDrive && !driveGoes)
        return when {
            !somethingStays -> Verdict.WOULD_DELETE_LAST_COPY
            deviceGoes -> Verdict.WOULD_REMOVE_DEVICE_COPY
            else -> Verdict.WOULD_REMOVE_DRIVE_COPY
        }
    }

    /**
     * Whether the cap would pick [entry] once unstarred. This entry's "Drive copy not proven" flag is cleared for the
     * question (the removal is only postponed until Drive proves it), and the cap is lowered by the largest recording.
     */
    private fun capPicks(entry: RecordingEntry, catalogue: List<RecordingEntry>, starredAfter: Set<String>, rules: Rules): Boolean {
        if (rules.capBytes <= 0L) return false
        val headroom = catalogue.maxOfOrNull { it.localSizeBytes ?: 0L } ?: 0L
        val candidates = catalogue.mapNotNull {
            StorageCapPolicy.candidateFor(it, it.displayName in starredAfter, rules.target, rules.template, rules.mergedNames)
                ?.let { c -> if (it.displayName == entry.displayName) c.copy(isOnlyCopy = false) else c }
        }
        val picked = StorageCapPolicy.selectForEviction(candidates, (rules.capBytes - headroom).coerceAtLeast(1L))
        return entry.displayName in picked
    }
}
