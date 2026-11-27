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

/**
 * The two questions the retention sweep asks before deleting anything, kept pure so they can be tested
 * without a device, a folder, or a clock.
 *
 * They are worth isolating because both are load-bearing for permanent deletion, and each has a failure
 * mode that costs a user their recordings: [isExpired] answering yes for a file whose age we never
 * established, or [isEligible] answering yes for a file CallVault did not write.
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
     * Whether a file found in a storage folder — as opposed to in our catalog — may be deleted by age.
     *
     * A storage folder is whichever folder the user picked, up to and including one they keep other audio
     * in. The first gate is the filename template: [startedAtMillis] is parsed from the timestamp CallVault
     * writes at the front of every recording's name, so anything without one was not written by us and is
     * left alone however old it is. Deleting a stranger's file would be a far worse bug than the one that
     * made this sweep read the folders in the first place.
     *
     * The second gate is imports, and it exists because the first one stops covering them. A file the user
     * imported is written by us and carries our timestamp, so the template alone would start letting the
     * sweep delete it — a voice note someone brought in to transcribe, destroyed overnight by a retention
     * period they set for their calls. Retention is a promise about how long a *call* is kept; an import
     * was never a call, and the user still has nowhere else to have put it.
     *
     * A parsed date alone is not proof of authorship (review C10): since 2.5.2 the list reads a day+time stamp
     * anywhere in a name, which other apps' audio carries too. So the whole name must also match a grammar
     * CallVault writes, given the [activeTemplate]; see [AuthoredName].
     */
    fun isEligible(displayName: String, startedAtMillis: Long?, activeTemplate: String): Boolean =
        startedAtMillis != null && AuthoredName.isCallVaultName(displayName, activeTemplate) && agesOut(displayName)

    /**
     * Whether age retention applies to [displayName] at all, wherever the file was found.
     *
     * Asked by the **catalogued** half of the sweep, which [isEligible] does not cover: a row in the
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
     * Whether a CATALOGUED row may be deleted by age or the size cap at all (review C10, second pass).
     *
     * The rescan and the first-run seed catalogue every audio file in the folder, other apps' included, so that
     * they show in the list. Being catalogued is therefore no proof CallVault wrote a file. Only a name that
     * passes [AuthoredName] against [activeTemplate], or a merge output (in [mergedNames]; the merge wrote it
     * whatever its name), may be deleted automatically. Imports are excluded separately ([agesOut]).
     */
    fun isOursToSweep(displayName: String, activeTemplate: String, mergedNames: Set<String>): Boolean =
        displayName in mergedNames || AuthoredName.isCallVaultName(displayName, activeTemplate)

    /**
     * [isOursToSweep] for a catalogued row: a row whose origin is UNKNOWN (an own write whose catalog row failed, G16 §4.2) is kept
     * like a foreign one, whatever its name: never deleted automatically until the drain proves it.
     */
    fun isOursToSweep(entry: RecordingEntry, activeTemplate: String, mergedNames: Set<String>): Boolean =
        entry.origin != com.baba.callvault.data.recordings.db.RecordingOrigin.UNKNOWN && isOursToSweep(entry.displayName, activeTemplate, mergedNames)
}
