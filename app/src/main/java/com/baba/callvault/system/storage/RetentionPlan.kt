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
 * ONE answer to "what would the next clean-up remove" (BabApps #157), pure, so the retention sweep and the storage review's second step
 * cannot disagree. The sweep asks the same small predicates ([localAgeDue], [driveAgeDue], [capCandidates]) before it does its own checks
 * (the other folder's marks, the same-run Drive check, the trash lock); [plan] chains them the way the sweep does: the age pass first, then
 * the size cap over what the age pass left.
 *
 * What it takes as FACTS, already resolved by the caller: the catalogue without superseded originals, the trash's names, and the names whose
 * phone copy ([Facts.keptLocal]) or Drive copy ([Facts.keptDrive]) a keep mark protects (either folder's mark, an unreadable one included).
 *
 * What it cannot see, and how it errs: the same-run check that a Drive copy is still there, and the on-demand proof of a Drive copy. With
 * [Settings.assumeDriveCopyProvable] a phone copy that has a Drive copy is assumed provable, so a preview may list a phone copy the sweep
 * then keeps, never the other way round. A last copy is never in doubt: it has no other copy to prove.
 */
object RetentionPlan {

    /** The clean-up settings, [now] as the sweep reads it. [sizesTrusted] false: no phone copy is removed. */
    data class Settings(
        val localDays: Int, val driveDays: Int, val capBytes: Long, val target: StorageTarget, val now: Long,
        val sizesTrusted: Boolean = true, val assumeDriveCopyProvable: Boolean = false,
    )

    data class Facts(
        val rows: List<RecordingEntry>, val mergedNames: Set<String>, val trashedNames: Set<String> = emptySet(),
        val keptLocal: Set<String> = emptySet(), val keptDrive: Set<String> = emptySet(),
    )

    /**
     * [localCopiesGone] and [driveCopiesGone]: the copies removed. [phoneCopyOnly]: the phone copy goes and a Drive copy stays (the
     * recording is kept). [lastCopy]: no copy is left, the recording is permanently deleted.
     */
    data class Outcome(
        val localCopiesGone: Set<String> = emptySet(), val driveCopiesGone: Set<String> = emptySet(),
        val phoneCopyOnly: Set<String> = emptySet(), val lastCopy: Set<String> = emptySet(),
    )

    /** The age pass wants [entry]'s phone copy: it has one, sizes are trusted, and it is older than the phone period. */
    fun localAgeDue(entry: RecordingEntry, sizesTrusted: Boolean, localCutoff: Long?): Boolean =
        entry.localUri != null && sizesTrusted && RetentionPolicy.isExpired(entry.lastModified, localCutoff)

    /** The age pass wants [entry]'s Drive copy: it has one and it is older than the Drive period. */
    fun driveAgeDue(entry: RecordingEntry, driveCutoff: Long?): Boolean =
        entry.driveUri != null && RetentionPolicy.isExpired(entry.lastModified, driveCutoff)

    /** The cap's candidates: one rule for the sweep and the plan. [isProtected] says whether a keep mark protects the entry's phone copy. */
    fun capCandidates(
        rows: List<RecordingEntry>, mergedNames: Set<String>, target: StorageTarget, isProtected: (RecordingEntry) -> Boolean,
    ): List<StorageCapPolicy.Candidate> = rows.mapNotNull { StorageCapPolicy.candidateFor(it, isProtected(it), target, mergedNames) }

    fun plan(facts: Facts, settings: Settings): Outcome {
        val localCutoff = RetentionPolicy.cutoffFor(settings.localDays, settings.now)
        val driveCutoff = RetentionPolicy.cutoffFor(settings.driveDays, settings.now)
        val localGone = HashSet<String>()
        val driveGone = HashSet<String>()
        for (entry in facts.rows) {
            val name = entry.displayName
            if (!RetentionPolicy.agesOut(name) || name in facts.trashedNames || !RetentionPolicy.isOursToSweep(entry, facts.mergedNames)) continue
            if (localAgeDue(entry, settings.sizesTrusted, localCutoff) && name !in facts.keptLocal && mayGo(entry, settings)) localGone += name
            if (driveAgeDue(entry, driveCutoff) && name !in facts.keptDrive) driveGone += name
        }
        if (settings.capBytes > 0L && settings.sizesTrusted) {
            // The cap sees what the age pass left: a removed copy is no longer there.
            val left = facts.rows.mapNotNull { e ->
                val n = e.displayName
                var r = e
                if (n in localGone) r = r.copy(localUri = null)
                if (n in driveGone) r = r.copy(driveUri = null, driveSizeBytes = null)
                r.takeIf { it.localUri != null || it.driveUri != null }
            }
            val candidates = capCandidates(left, facts.mergedNames, settings.target) { it.displayName in facts.keptLocal }
                .map { c -> if (settings.assumeDriveCopyProvable) c.copy(isOnlyCopy = left.first { it.displayName == c.displayName }.let { settings.target != StorageTarget.LOCAL && it.driveUri == null }) else c }
            // The trash refuses a delete at the lock, but the cap still counted the row.
            localGone += StorageCapPolicy.selectForEviction(candidates, settings.capBytes).filter { it !in facts.trashedNames }
        }
        val byName = facts.rows.associateBy { it.displayName }
        val phoneOnly = HashSet<String>()
        val last = HashSet<String>()
        for (name in localGone + driveGone) {
            val e = byName[name] ?: continue
            val localLeft = e.localUri != null && name !in localGone
            val driveLeft = e.driveUri != null && name !in driveGone
            if (!localLeft && !driveLeft) last += name
            else if (name in localGone && driveLeft) phoneOnly += name
        }
        return Outcome(localGone, driveGone, phoneOnly, last)
    }

    private fun mayGo(entry: RecordingEntry, s: Settings): Boolean =
        if (s.assumeDriveCopyProvable) s.target == StorageTarget.LOCAL || entry.driveUri != null
        else RetentionPolicy.deviceCopyMayGo(s.target, entry)
}
