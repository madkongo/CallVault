/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.AuthoredName
import com.baba.callvault.data.recordings.ImportedRecording
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin

/**
 * The two questions the retention sweep asks before deleting anything, kept pure so they can be tested
 * without a device, a folder, or a clock.
 *
 * They are worth isolating because both are load-bearing for permanent deletion, and each has a failure
 * mode that costs a user their recordings: [isExpired] answering yes for a file whose age we never
 * established, or [isOursToSweep] answering yes for a file CallVault cannot prove it wrote.
 */
object RetentionPolicy {

    private const val DAY_MS = 24L * 60L * 60L * 1000L

    /**
     * The instant before which a copy has outlived [days], or null when [days] means keep-forever (0 or
     * less). A null cutoff deletes nothing, which is how "keep forever" is enforced everywhere.
     */
    /**
     * Whether turning "same period for device and Drive" on would make Drive delete more than it does now (review C51):
     * Drive kept forever becoming N days, or a longer Drive period shortened to the device's. Linking copies the device
     * period onto Drive, and the nightly sweep then removes Drive copies that may be the only ones.
     */
    fun linkingShortensDrive(localDays: Int, driveDays: Int): Boolean =
        localDays > 0 && (driveDays == 0 || localDays < driveDays)

    fun cutoffFor(days: Int, now: Long): Long? = if (days > 0) now - days * DAY_MS else null

    /**
     * Whether a copy last modified at [lastModified] has outlived [cutoff].
     *
     * An undated copy (0) is never expired. That is deliberate and not a technicality: a file we cannot
     * date is not "very old", it is one we know nothing about, and deleting on that basis turns a
     * metadata gap into data loss. The sweep leaves it alone for ever rather than guess.
     */
    fun isExpired(lastModified: Long, cutoff: Long?): Boolean =
        cutoff != null && lastModified > 0L && lastModified < cutoff

    /**
     * Whether age retention applies to [displayName] at all, wherever the file was found.
     *
     * Asked by the **catalogued** half of the sweep, which the untracked pass does not cover: a row in the
     * catalog needs no filename test, because CallVault put it there. It still needs this one.
     *
     * Stamping an import with the import time — which is what catalogues it — was enough to stop a
     * two-year-old voice note being deleted the night it arrived. It is not enough after that: once
     * the retention period elapses, the catalogued pass would delete it like anything else, and for
     * an import that is not the routine loss of a device copy. There is no Drive copy to survive it,
     * because CallVault refuses to make one, so the delete destroys the only copy of something the
     * user handed us, plus its transcript. Retention is a promise about how long a *call* is kept;
     * an import was never a call.
     */
    fun agesOut(displayName: String): Boolean = !ImportedRecording.isImported(displayName)

    /**
     * Whether the age rule may delete [displayName] at all: not an import, and not starred.
     *
     * Starred recordings were spared by the size cap but not by age, while the cap's own caption says starred
     * recordings are never deleted — so a user reading the two settings side by side was misled. Found by the
     * settings-name audit; the maintainer chose "never auto-delete starred" (2026-11-03).
     */
    fun mayAgeOut(displayName: String, starred: Set<String>): Boolean =
        agesOut(displayName) && displayName !in starred

    /**
     * Whether retention or the size cap may delete [entry]'s DEVICE copy under [target] (review C7).
     *
     * Device-only mode keeps its old meaning: the user chose one copy and a period for it. In Both or Drive mode
     * the device copy is the only one until the upload lands, so it may go only once the catalog holds a Drive
     * copy of exactly the same, known size. An upload that failed, has not run yet, or stopped short leaves the
     * device copy in place, to be swept on a later run after the Drive copy is proven.
     *
     * A Drive copy a presence pass has once found missing from a complete listing (`driveGoneFirstAt`, G16-B) is no proof either: its
     * reference is kept for a day until a second reading decides (r3 N1), and in that day the device copy may be the only one left.
     */
    fun deviceCopyMayGo(target: StorageTarget, entry: RecordingEntry): Boolean {
        if (target == StorageTarget.LOCAL) return true
        if (entry.driveGoneFirstAt != null) return false
        val local = entry.localSizeBytes ?: return false
        // Q36 (round 4): a listed size never counts; only our confirmed upload or a recorded proof of THIS Drive copy does. The same-run
        // metadata check by URI is the caller's (RetentionSweepWorker), right before the delete.
        return entry.driveUri != null && local > 0L && entry.driveSizeBytes == local && DriveEvidence.isStrong(entry)
    }

    /**
     * Whether a NAME looks like one CallVault writes. NEVER a delete gate: retention deletes only on [isOursToSweep]. It exists for
     * the unstar check, which must ask when a row it cannot judge yet (missing, or UNKNOWN until the own-publish drain upgrades it) might
     * be swept later: over-asking is its safe direction (BabApps #157).
     */
    internal fun mayBeSweptByNameOnly(displayName: String, activeTemplate: String, mergedNames: Set<String>): Boolean =
        displayName in mergedNames || AuthoredName.isCallVaultName(displayName, activeTemplate)

    /**
     * Whether a CATALOGUED row may be deleted by age or the size cap: PROOF of authorship (BabApps #157, review C10), never a name
     * pattern. Retention is permanent deletion, and the folder can hold other apps' audio whose name fits a custom template.
     *
     * - The five writer origins (RECORDED, MERGED, RESCUED, WAITING, REPAIRED): CallVault published this document, proven by its own
     *   publish URI ([RecordingOrigin.merge]). Whatever the name.
     * - CONFIRMED: the user said "this file is mine". Nothing writes it in 2.5.3 (BabApps #594), but a row that has it is the user's own.
     * - A merge output (in [mergedNames], from the merge parts table CallVault wrote).
     * - LEGACY: AMBIGUOUS, since before v9 the rescan and the seed catalogued other apps' audio too. Only with a built-in `{date}` name,
     *   never the active template.
     * - FOUND, DRIVE_SEEN, UNKNOWN, IMPORTED: never (a merge output excepted for FOUND and DRIVE_SEEN).
     *
     * A `when` over every origin with no else: a new origin must be decided here to compile.
     */
    fun isOursToSweep(entry: RecordingEntry, mergedNames: Set<String>): Boolean = when (entry.origin) {
        RecordingOrigin.RECORDED, RecordingOrigin.MERGED, RecordingOrigin.RESCUED, RecordingOrigin.WAITING,
        RecordingOrigin.REPAIRED, RecordingOrigin.CONFIRMED -> true
        RecordingOrigin.FOUND, RecordingOrigin.DRIVE_SEEN -> entry.displayName in mergedNames
        RecordingOrigin.LEGACY -> entry.displayName in mergedNames || AuthoredName.isBuiltInName(entry.displayName)
        RecordingOrigin.UNKNOWN, RecordingOrigin.IMPORTED -> false
    }
}
