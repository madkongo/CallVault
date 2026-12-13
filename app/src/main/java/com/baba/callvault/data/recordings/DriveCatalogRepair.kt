/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.merge.MergeGuard
import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.TranscriptRekey
import androidx.core.net.toUri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Re-points catalog rows whose Drive URI was issued under a folder grant we no longer hold.
 *
 * **Why a stored Drive URI stops working.** Google Drive's SAF document URIs carry the account slot they
 * were issued for — `…/tree/acc=1;doc=encoded=…`. That slot is an index, not an identity, and Drive
 * renumbers it when accounts are added, removed or re-ordered. Measured on 2026-08-04: every stored URI
 * pointed at `acc=1`, the live grant was `acc=4`, and every Drive call threw
 * `SecurityException: Permission Denial` — uploads, deletes and folder listings alike. Re-picking the
 * folder in Settings restores the grant, but does nothing for the URIs already written into the catalog.
 *
 * **Why that would otherwise be permanent.** A row holding a dead Drive URI is stuck between the two
 * halves of the retention sweep: the catalog pass tries the dead URI and fails for ever, while the
 * untracked pass skips the file because the row claims a Drive copy already exists. The recording becomes
 * undeletable — the same shape of trap that stranded 124 files, arrived at from the other direction.
 *
 * So each sweep re-points what it can and forgets only what is genuinely absent, and the file is then
 * governed normally again.
 */
object DriveCatalogRepair {

    private const val TAG = "CV:DriveRepair"

    /**
     * Matches stale rows against the live folder listing by display name, re-pointing each to its real
     * URI. A row it cannot find keeps its Drive reference unless it still has a device copy; see [repairFor].
     *
     * Enumerates the Drive folder itself rather than sharing the sweep's later listing: this runs once a
     * day, off the recording path, and the sweep's own scan has to see the repaired state rather than the
     * one this started from. Never throws; returns how many rows were changed.
     */
    suspend fun reconcile(context: Context): Int = withContext(Dispatchers.IO) {
        runCatching {
            val folder = AppPreferences(context).getDriveFolderUri() ?: return@withContext 0
            val folderUri = folder.toString()
            val stale = RecordingCatalog.all(context)
                .mapNotNull { row -> row.driveUri?.let { uri -> row to uri } }
                .filter { (_, uri) -> isStaleReference(uri, folderUri) }
            if (stale.isEmpty()) return@withContext 0

            val live = RecordingsRepository.enumerateFolder(context, folder).associateBy { it.displayName }
            var repointed = 0
            var forgotten = 0
            var kept = 0
            var settled = 0
            for ((row, driveUri) in stale) {
                MergeGuard.unlessHeld(context, row.displayName, MergeGuard.Act.RESCAN) {
                    if (RecordingDatabase.get(context).recordingDao().findByName(row.displayName) != row) return@unlessHeld
                    when (repairFor(row, live.keys)) {
                        Repair.REPOINT -> {
                            val match = live.getValue(row.displayName)
                            RecordingCatalog.markDrive(
                                context = context,
                                displayName = row.displayName,
                                driveUri = match.uri,
                                driveSizeBytes = match.sizeBytes.takeIf { it > 0L },
                                deleteLocalAfter = false,
                                origin = RecordingOrigin.DRIVE_SEEN,
                                lastModified = row.lastModified,
                            )
                            // markDrive clears both Drive-gone marks with the new copy (carry b): a doubted row is judged afresh (L1).
                            if (row.driveGoneFirstAt != null || row.driveGoneAt != null) settled++
                            repointed++
                        }
                        // The device copy keeps the row (and its transcript); only the dead reference goes, and
                        // the sync sweep sends the device copy to the current folder.
                        Repair.DROP_REFERENCE -> {
                            RecordingCatalog.removeCopyByUri(context, driveUri.toUri(), reason = null)
                            // L1 (rv-g16b L1(b)): the marks were evidence about the OLD folder's copy; with its reference gone they are
                            // dropped, so the row is judged against the new folder (re-uploaded there by the normal path) and retention no
                            // longer keeps its device copy on a doubt nothing can ever settle.
                            if ((row.driveGoneFirstAt != null || row.driveGoneAt != null) &&
                                RecordingDatabase.get(context).recordingDao().clearDriveGoneMarks(row.displayName) > 0
                            ) settled++
                            forgotten++
                        }
                        Repair.KEEP -> kept++
                    }
                } ?: run { kept++ }
            }
            if (kept > 0) {
                AppLogger.i(
                    TAG,
                    "Kept $kept stale Drive reference(s): Drive-only recordings, or no listing to judge them by " +
                        "(listed ${live.size}); absence from this folder does not prove them deleted",
                )
            }
            AppLogger.i(TAG, "Drive references repaired: $repointed re-pointed, $forgotten forgotten")
            if (settled > 0) {
                com.baba.callvault.integrations.adb.UsbDebuggingEvents.record(
                    context, SafeLine.of(LibraryLines.DRIVE_DOUBTED_ROWS_SETTLED, Arg.count(settled)),
                )
            }
            repointed + forgotten
        }.getOrElse {
            AppLogger.w(TAG, "Could not repair Drive references: ${it.message}")
            0
        }
    }

    /** What [reconcile] does with one stale Drive reference. */
    internal enum class Repair { REPOINT, DROP_REFERENCE, KEEP }

    /**
     * The repair for one stale [row], given the names in the current Drive folder (review C8).
     *
     * Found by name: re-point it. Not found: the row is forgotten only as far as is safe. Absence from the CURRENT
     * folder is no proof the file is gone (picking a different Drive folder makes every old reference absent), so a
     * Drive-only row is kept as it is, transcript and all; [DrivePresencePass] decides those with its own two proofs. A
     * row that still has its device copy loses just the dead reference. An empty listing (failed or genuinely
     * empty) is no evidence at all, so nothing is dropped.
     */
    internal fun repairFor(row: RecordingEntry, liveNames: Set<String>): Repair = when {
        row.displayName in liveNames -> Repair.REPOINT
        // L1: a doubted row (one listed GONE in the OLD folder) with its device copy: its reference is a grant we no longer hold and the
        // doubt can never be settled there, so it is dropped even on an empty listing; the device copy stays and is re-uploaded (the
        // copier finds an existing copy by name first, so a listing that failed costs no duplicate).
        row.driveGoneFirstAt != null && row.localUri != null -> Repair.DROP_REFERENCE
        liveNames.isEmpty() -> Repair.KEEP
        row.localUri != null -> Repair.DROP_REFERENCE
        else -> Repair.KEEP
    }

    /**
     * Whether [documentUri] was issued under a different SAF tree than [folderUri] — i.e. a grant we no
     * longer hold.
     *
     * Compared rather than probed on purpose. A failed call cannot tell "this URI is dead" from "Drive is
     * offline", and clearing a row on a transient failure is how recordings got lost in the first place;
     * the tree the URI was minted under is a fact we can read locally, with no network and no ambiguity.
     * Anything without a tree segment is left alone — unjudged rather than assumed stale.
     */
    internal fun isStaleReference(documentUri: String, folderUri: String): Boolean {
        val docTree = treeIdOf(documentUri) ?: return false
        val folderTree = treeIdOf(folderUri) ?: return false
        return authorityOf(documentUri) != authorityOf(folderUri) || docTree != folderTree
    }

    /** The `tree/<id>` segment of a SAF URI, or null when it has none (e.g. a plain document URI). */
    private fun treeIdOf(uri: String): String? {
        val marker = "/tree/"
        val start = uri.indexOf(marker)
        if (start < 0) return null
        return uri.substring(start + marker.length).substringBefore('/').takeIf { it.isNotEmpty() }
    }

    /** The authority of a `content://authority/…` URI, or null when it does not look like one. */
    private fun authorityOf(uri: String): String? {
        val start = uri.indexOf("://")
        if (start < 0) return null
        return uri.substring(start + 3).substringBefore('/').takeIf { it.isNotEmpty() }
    }

    // ---- Copies deleted in Drive itself: decided by [DrivePresencePass], in its own worker (G16 §3.1) --------------

    /**
     * Forgets one Drive copy proven gone ([DrivePresencePass]). A copy that was the recording's LAST (a Drive-only row) first has its transcript,
     * notes, star and tags set aside under a key of their own, as the device rescan does ([ForgottenRecordings.park]); the
     * data is never cascaded away on a guess about Drive (N2-029, BabApps #431). If it cannot be set aside the row stays and
     * the next pass tries again.
     */
    internal suspend fun forgetGoneCopy(context: Context, uri: String) {
        val row = RecordingDatabase.get(context).recordingDao().findByUri(uri)
        if (row != null && row.localUri == null) {
            val parked = ForgottenRecordings.park(context, row.copy(localSizeBytes = row.localSizeBytes ?: row.driveSizeBytes))
            if (parked == null && TranscriptRekey.hasData(context, row.displayName)) {
                AppLogger.w(TAG, "A call deleted in Drive has data that could not be set aside; its row is kept for the next pass")
                return
            }
        }
        RecordingCatalog.removeCopyByUri(context, uri.toUri(), reason = null)
    }
}
