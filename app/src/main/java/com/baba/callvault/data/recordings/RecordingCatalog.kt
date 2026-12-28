/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.userdata.UserDataReconciler
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * App-facing facade over the recordings catalog ([RecordingEntry] / Room). This is CallVault's source
 * of truth for which recordings exist and where each copy lives, so the Home list never has to query a
 * cloud provider's (Google Drive's) eventually-consistent folder listing.
 *
 * Lifecycle of a row:
 *  1. [recordLocal] — written when a recording finishes (the file is on the device).
 *  2. [markDrive]   — the post-call copy ([com.baba.callvault.system.storage.RecordingCopyWorker]) or the
 *                     scheduled sweep ([com.baba.callvault.system.storage.SyncSweepWorker]) stamps the
 *                     Drive copy onto the same row by name (clearing the local copy for DRIVE-only mode).
 *  3. [removeName] / [removeCopyByUri] — when the user deletes a recording (all copies, or one copy).
 *
 * For recordings the catalog does not know yet (before it existed, after a reinstall or a recreate), [CatalogSeedWorker] seeds
 * it from the folders in batches ([seedBatch]), off the list path (G16 §3.3). All operations are best-effort and never throw; on a DB failure they log and move on.
 */
object RecordingCatalog {

    private const val TAG = "CV:RecordingCatalog"

    private fun dao(context: Context) = RecordingDatabase.get(context).recordingDao()

    /**
     * Records (or refreshes) the device-folder copy of a finished recording, preserving any Drive copy
     * already stamped on the same-named row. Called at record-finish for every storage target.
     *
     * [origin] says who put the file there (G16 §4.2); a writer passes its own origin and [localUri] is the URI its publish returned,
     * which is the proof [RecordingOrigin.merge] needs to replace a FOUND, DRIVE_SEEN, UNKNOWN or LEGACY row.
     */
    suspend fun recordLocal(context: Context, displayName: String, localUri: Uri, sizeBytes: Long, lastModified: Long, origin: RecordingOrigin) {
        recordLocalReporting(context, displayName, localUri, sizeBytes, lastModified, origin)
    }

    /**
     * [recordLocal], returning what went wrong: null when the row was written, else the exception that
     * [recordLocal] swallows. For the end-of-call log, which has to say whether the write really happened.
     */
    suspend fun recordLocalReporting(
        context: Context, displayName: String, localUri: Uri, sizeBytes: Long, lastModified: Long, origin: RecordingOrigin,
        fromDrain: Boolean = false,
    ): Throwable? {
        val shownName = Arg.recording(displayName)
        return runCatching {
            if (origin.isOwnWriter && takeDebugFault()) throw java.io.IOException("debug fault g16_record_local_fail")
            val db = RecordingDatabase.get(context)
            val conflict = db.withTransaction {
                val dao = db.recordingDao()
                // The origin first, against the row's OLD device copy: the proof is "that copy is unknown or is the URI we published".
                val provenUri = localUri.toString().takeIf { origin.isOwnWriter || origin == RecordingOrigin.IMPORTED }
                val outcome = dao.mergeOrigin(displayName, origin, provenUri)
                val existing = dao.findByName(displayName)
                val merged = (existing ?: RecordingEntry(displayName, origin = origin)).copy(
                    localUri = localUri.toString(),
                    localSizeBytes = sizeBytes.takeIf { it > 0L },
                    lastModified = lastModified.takeIf { it > 0L } ?: existing?.lastModified ?: 0L,
                    // The fingerprint describes one file: kept only while it is still that file.
                    fingerprint = existing?.fingerprint?.takeIf {
                        existing.localUri == localUri.toString() && existing.localSizeBytes == sizeBytes.takeIf { s -> s > 0L }
                    },
                )
                dao.upsert(merged)
                // A new recording under the name (another device document): the old Drive-gone marks were about another call (§4.4).
                if (existing != null && existing.localUri != localUri.toString()) dao.clearDriveGoneMarks(displayName)
                outcome == RecordingOrigin.MergeOutcome.CONFLICT
            }
            if (conflict) UsbDebuggingEvents.record(context, SafeLine.of(LibraryLines.CATALOG_ORIGIN_CONFLICT, shownName))
        }.also { written ->
            // After a committed write only (round 2, L9): a failure to schedule these is not a failed write, so it never reaches the
            // ledger or the call-end log's "not catalogued".
            if (written.isSuccess) {
                // An app call: the two halves of one cut by a phone call are joined later, off this path (audit #7).
                runCatchingSuspend { com.baba.callvault.data.merge.AppCallJoinSuggestion.scheduleIfAppCall(context, displayName) }
                runCatchingSuspend { FingerprintBackfill.schedule(context) }
            }
        }.onFailure {
            AppLogger.w(TAG, "recordLocal('$displayName') failed: ${it.message}")
            if (origin.isOwnWriter && !fromDrain) rememberOwnPublish(context, displayName, localUri, origin)
        }.exceptionOrNull()
    }

    /**
     * An own writer's catalog write failed (G16 §4.2, H1): the file goes into the own-publish ledger, so the rescan or the seed records
     * it as UNKNOWN (copied, never moved or deleted) rather than FOUND (foreign), and [OwnPublishDrain] retries the write. If the ledger
     * cannot be written either, the always-on line says so: the file will then read as foreign until the user's switch (R3).
     */
    private fun rememberOwnPublish(context: Context, displayName: String, localUri: Uri, origin: RecordingOrigin) {
        if (OwnPublishLedger.append(context, displayName, origin, localUri.toString())) {
            OwnPublishDrain.schedule(context)
        } else {
            val shownName = Arg.recording(displayName)
            UsbDebuggingEvents.record(context, SafeLine.of(LibraryLines.CATALOG_OWN_WRITE_NOT_RECORDED, shownName))
        }
    }

    /** `g16_record_local_fail` (debug builds): the NEXT own write fails, once per process. */
    private val debugFaultTaken = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun takeDebugFault(): Boolean =
        com.baba.callvault.server.DebugFaults.current().has(com.baba.callvault.server.DebugFaults.Fault.G16_RECORD_LOCAL_FAIL) &&
            debugFaultTaken.compareAndSet(false, true)

    /** Tests only: the `g16_record_local_fail` fault may be taken again. */
    @androidx.annotation.VisibleForTesting
    internal fun resetDebugFaultForTest() = debugFaultTaken.set(false)

    /**
     * The recording called [from] was renamed to [to] in the device folder (C100): its row moves to the new name with
     * its Drive copy, duration and un-merge manifest, and NOTHING is cascaded away (unlike [removeName]). The caller
     * moves the transcript data first ([com.baba.callvault.data.transcripts.TranscriptRekey]). False when there was no
     * row under [from] to move, or it failed; then nothing changed.
     */
    suspend fun renameLocal(
        context: Context, from: String, to: String, localUri: Uri, sizeBytes: Long, lastModified: Long,
        renameDrive: (Context, Uri, String, Long?) -> Uri? = ::renameDriveCopy,
    ): Boolean = withContext(NonCancellable) {
        runCatching {
            val db = RecordingDatabase.get(context)
            val before = db.recordingDao().findByName(from) ?: return@runCatching false
            val target = db.recordingDao().findByName(to)
            // The Drive copy the new row carries (N2-003, BabApps #431). The new name's own copy, if it has one, stays as it is.
            // Otherwise the old name's copy is RENAMED with the call, so no copy is stranded under a name the catalog does not
            // know (an untracked file that retention ages out while the sweep uploads a second one). Renamed only when Drive
            // still holds the size the catalog proved; if the rename cannot be done the row keeps the OLD reference, flagged
            // stale, so the copy stays tracked and starred, and the next upload of the new name settles it ([markDrive]).
            var renamedDrive: Uri? = null
            var stale = false
            val driveUri: String?
            val driveSize: Long?
            when {
                target?.driveUri != null -> { driveUri = target.driveUri; driveSize = target.driveSizeBytes }
                before.driveUri != null -> {
                    renamedDrive = renameDrive(context, Uri.parse(before.driveUri), to, before.driveSizeBytes)
                    stale = renamedDrive == null
                    driveUri = renamedDrive?.toString() ?: before.driveUri
                    // Renamed after its size was proven: still proof. Left under the old name: tracked and protected, but no proof of a
                    // backup for the new name until the upload of that name is proven, so the device copy cannot be swept on it.
                    driveSize = if (stale) null else before.driveSizeBytes
                }
                else -> { driveUri = null; driveSize = null }
            }
            val moved = db.withTransaction {
                val dao = db.recordingDao()
                val old = dao.findByName(from) ?: return@withTransaction false
                dao.upsert(
                    old.copy(
                        displayName = to,
                        localUri = localUri.toString(),
                        localSizeBytes = sizeBytes.takeIf { it > 0L } ?: old.localSizeBytes,
                        driveUri = driveUri,
                        driveSizeBytes = driveSize,
                        driveNameStale = stale,
                        lastModified = lastModified.takeIf { it > 0L } ?: old.lastModified,
                    )
                )
                db.mergePartDao().renameMerged(from, to)
                dao.deleteByName(from)
                true
            }
            if (!moved && renamedDrive != null) renameDrive(context, renamedDrive, from, null) // put the Drive name back
            moved
        }.getOrElse {
            AppLogger.w(TAG, "renameLocal failed: ${it.message}")
            false
        }
    }

    /**
     * Renames the Drive document at [uri] to [newName] when Drive still holds [expectedSize] bytes; the renamed document's URI,
     * or null when the size is not proven or the provider refuses (it answers null on failure).
     */
    internal fun renameDriveCopy(context: Context, uri: Uri, newName: String, expectedSize: Long?): Uri? {
        if (expectedSize != null) {
            val size = com.baba.callvault.system.storage.SafHelper.documentSize(context, uri)
            if (expectedSize <= 0L || size != expectedSize) {
                AppLogger.w(TAG, "The Drive copy was not renamed with its call: its size is not the one that was proven")
                return null
            }
        }
        return runCatching { android.provider.DocumentsContract.renameDocument(context.contentResolver, uri, newName) }
            .onFailure { AppLogger.w(TAG, "The Drive copy could not be renamed: ${it.javaClass.simpleName}") }
            .getOrNull()
    }

    /**
     * Stamps the Drive copy onto the recording named [displayName] (creating a Drive-only row if the
     * recording is not yet catalogued). When [deleteLocalAfter] is true (DRIVE-only mode), the local
     * copy reference is cleared because the worker deletes the on-device file after copying.
     *
     * [lastModified] is only consulted when a Drive-ONLY row has to be created, where there is no device
     * copy to have supplied one. It matters because a row with no timestamp is one the retention sweep
     * refuses to age out (it will not delete a recording whose age it cannot establish), so a Drive-only
     * row created without it would never expire. The sync path leaves it at 0 as before: it always stamps
     * Drive onto a row [recordLocal] has already dated.
     *
     * [origin] is written only when this inserts a row (every caller passes [RecordingOrigin.DRIVE_SEEN]: a file first met in Drive
     * carries no proof that CallVault wrote it, G16 §4.2); an existing row's origin is never changed here.
     */
    suspend fun markDrive(
        context: Context,
        displayName: String,
        driveUri: Uri,
        driveSizeBytes: Long?,
        deleteLocalAfter: Boolean,
        origin: RecordingOrigin,
        lastModified: Long = 0L,
        /** BabApps #582 D15: the caller's own upload lease, which lets the stamp pass a claim that is still draining. */
        lease: com.baba.callvault.system.storage.UploadLeases.Lease? = null,
    ): StampResult = withContext(NonCancellable) {
        // Not cancellable: by the time this runs the file IS in Drive. A worker stopped at this moment
        // ("markDrive failed: Job was cancelled", Honor BVL-N49, 2026-11-03) left the row looking unsynced,
        // which is the symptom the "not reaching Drive" warning counts. It is one small database write.
        // The Drive sweep uploads sidecars too (.md transcripts, .json details; GitHub #49), but they are
        // not recordings: a row for one shows up in retention, the health check and the library
        // (BabApps item 6). The upload itself is untouched; only the catalog entry is skipped.
        // Narrow on purpose: only a sidecar extension is skipped. A recording whose extension is not on the
        // audio list (the folder scan also accepts audio by MIME type) must still get its Drive stamp, or
        // the health check warns that recordings are not reaching Drive when they are.
        if (isSidecarFile(displayName)) return@withContext StampResult.STAMPED
        // BabApps #582 D15 (the adoption guard): a call a merge or un-merge holds is never stamped, and a landing for a hidden merge part
        // never makes a row (it would un-hide the part). Every caller holds the delete lock, so the answer cannot go stale before the write.
        if (com.baba.callvault.data.merge.MergeGuard.verdict(context, displayName, com.baba.callvault.data.merge.MergeGuard.Act.STAMP, lease) !=
            com.baba.callvault.data.merge.MergeGuard.Verdict.FREE
        ) {
            com.baba.callvault.data.merge.MergeGuard.noteHeld(context, com.baba.callvault.data.merge.MergeGuard.Act.STAMP)
            return@withContext StampResult.REFUSED_HELD
        }
        var result = StampResult.STAMPED
        runCatching {
            val dao = dao(context)
            val size = driveSizeBytes?.takeIf { it > 0L }
            val existing = dao.findByName(displayName)
            if (existing == null && RecordingDatabase.get(context).mergePartDao().mergedNameContaining(displayName) != null) {
                result = StampResult.REFUSED_HIDDEN_PART
                runCatchingSuspend {
                    com.baba.callvault.system.diagnostics.CallEndLog.record(
                        context, SafeLine.of(com.baba.callvault.utils.safelog.templates.UnMergeLines.LANDED_FOR_HIDDEN_PART, Arg.code(origin)),
                    )
                }
                return@runCatching
            }
            if (existing?.driveNameStale == true && existing.driveUri != driveUri.toString()) {
                // The row tracks a copy under the OLD name (N2-003). The new name is now in Drive; the old copy goes only when it is
                // proven to be the same call: the uploaded size equals the device copy's. Until then the row keeps the old reference.
                if (size == null || size != existing.localSizeBytes) {
                    AppLogger.w(TAG, "A Drive upload under the new name is not proven yet; the old-name copy is kept and tracked")
                    return@runCatching
                }
                dao.upsert(existing.copy(driveUri = driveUri.toString(), driveSizeBytes = size, driveNameStale = false, driveGoneAt = null, driveGoneFirstAt = null, driveSeenEqualAt = null))
                existing.driveUri?.let { old ->
                    val gone = com.baba.callvault.system.storage.SafHelper.deleteDocument(
                        androidx.documentfile.provider.DocumentFile.fromSingleUri(context, Uri.parse(old)), "the old-name Drive copy",
                    )
                    if (!gone) AppLogger.w(TAG, "The old-name Drive copy could not be removed; it stays as an extra file")
                }
                if (deleteLocalAfter) dao.clearLocal(displayName)
                return@runCatching
            }
            if (existing == null) {
                dao.upsert(
                    RecordingEntry(
                        displayName = displayName,
                        driveUri = driveUri.toString(),
                        driveSizeBytes = size,
                        lastModified = lastModified.takeIf { it > 0L } ?: 0L,
                        origin = origin,
                    )
                )
            } else {
                dao.setDrive(displayName, driveUri.toString(), size)
                // A Drive copy exists again (re-uploaded, or listed): the Drive-gone marks are evidence about a copy that is back.
                if (dao.clearDriveGoneMarks(displayName) > 0) AppLogger.i(TAG, "A Drive copy is back; its Drive-gone marks are cleared")
                if (deleteLocalAfter) dao.clearLocal(displayName)
            }
        }.onFailure {
            AppLogger.w(TAG, "markDrive('$displayName') failed: ${it.message}")
            result = StampResult.FAILED
        }
        result
    }

    /** What [markDrive] did (BabApps #582 D15). Only [STAMPED] recorded the copy. */
    enum class StampResult { STAMPED, REFUSED_HIDDEN_PART, REFUSED_HELD, FAILED }

    /**
     * Remembers [durationSeconds] for [displayName] so the file never has to be opened for it again.
     *
     * Only ever called with a positive value: a failed read stays uncached so a transient failure
     * cannot become a permanent wrong answer, which is the behaviour before this cache existed.
     */
    suspend fun setDuration(context: Context, displayName: String, durationSeconds: Long) {
        runCatching {
            if (dao(context).setDuration(displayName, durationSeconds) == 0) {
                AppLogger.w(TAG, "setDuration('$displayName'): no catalog row by that name, so the ${durationSeconds}s was not stored")
            }
        }
            .onFailure { AppLogger.w(TAG, "setDuration('$displayName') failed: ${it.message}") }
    }

    private const val MIGRATIONS_FILE = "cv_catalog_migrations"
    private const val KEY_DRIVE_SIZES_FORGOTTEN = "drive_sizes_unconfirmed_forgotten"

    /**
     * Once per install: forgets the stored Drive size of rows with a device copy (review C7 follow-up).
     *
     * Before C7 every path that stamped a Drive copy recorded the DEVICE size as the Drive size, confirmed by Drive
     * or not, and retention takes an equal Drive size as proof the call reached Drive. Those stamps cannot be told
     * from real ones, so they are dropped on every row with a device copy, the rows retention trusts; the Drive
     * sweep, the folder scan and the Drive repair, which record only sizes Drive listed, re-confirm them. Drive-only
     * rows keep their size: retention never relies on it, nothing would re-confirm it, and the list shows it. The flag is set only after the update succeeds, so a failure retries.
     */
    suspend fun forgetUnconfirmedDriveSizesOnce(context: Context): Boolean =
        forgetUnconfirmedDriveSizesOnceWith(context) { dao(context).clearDeviceRowDriveSizes() }

    /**
     * [forgetUnconfirmedDriveSizesOnce] with the clear passed in, so a test can make it fail. True once the clear
     * has succeeded (now or on an earlier run); false when it failed, which the retention sweep must treat as
     * "old sizes may still be trusted wrongly" and delete no device copy. Cancellation is rethrown.
     */
    internal suspend fun forgetUnconfirmedDriveSizesOnceWith(context: Context, clear: suspend () -> Int): Boolean {
        val state = context.getSharedPreferences(MIGRATIONS_FILE, Context.MODE_PRIVATE)
        if (state.getBoolean(KEY_DRIVE_SIZES_FORGOTTEN, false)) return true
        val cleared = try {
            clear()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not forget the unconfirmed Drive sizes; retrying next time: ${e.message}")
            return false
        }
        // commit(), not apply(): the flag must be on disk before anything trusts the sizes again.
        if (!state.edit().putBoolean(KEY_DRIVE_SIZES_FORGOTTEN, true).commit()) {
            AppLogger.w(TAG, "Forgot $cleared Drive size(s) but could not record it; doing it again next time")
        }
        AppLogger.i(TAG, "Forgot $cleared unconfirmed Drive size(s) from before Drive sizes were checked; a Drive listing re-confirms them")
        return true
    }

    private const val KEY_DRIVE_SIZES_RECONFIRMED = "drive_sizes_reconfirmed_since_forgotten"

    /**
     * Records that a Drive sweep finished after the one-time clear, so the Drive sizes it lists have been stamped
     * again. Until then, retention's "kept for Drive" count would include every expired call whose size was just
     * cleared, and the notice would cry wolf (review C7/N3). A no-op before the clear has happened.
     */
    fun markDriveSizesReconfirmed(context: Context) {
        val state = context.getSharedPreferences(MIGRATIONS_FILE, Context.MODE_PRIVATE)
        if (!state.getBoolean(KEY_DRIVE_SIZES_FORGOTTEN, false) || state.getBoolean(KEY_DRIVE_SIZES_RECONFIRMED, false)) return
        state.edit().putBoolean(KEY_DRIVE_SIZES_RECONFIRMED, true).apply()
        AppLogger.i(TAG, "A Drive sweep finished after the old Drive sizes were cleared; they are re-confirmed")
    }

    /** Whether a Drive sweep has finished since the one-time clear; see [markDriveSizesReconfirmed]. */
    fun areDriveSizesReconfirmed(context: Context): Boolean =
        context.getSharedPreferences(MIGRATIONS_FILE, Context.MODE_PRIVATE).getBoolean(KEY_DRIVE_SIZES_RECONFIRMED, false)

    /** Whether [displayName] has a catalog row; null when the catalog cannot be read. Never throws. */
    suspend fun contains(context: Context, displayName: String): Boolean? =
        runCatching { dao(context).findByName(displayName) != null }.getOrElse {
            AppLogger.w(TAG, "contains() failed: ${it.message}"); null
        }

    /**
     * All catalogued recordings, or null when the catalog could not be read: for callers that must tell "failed"
     * from "empty", such as the retention sweep's "kept for Drive" count (review N3). Never throws.
     */
    suspend fun allOrNull(context: Context): List<RecordingEntry>? =
        runCatching { dao(context).getAll() }.getOrElse {
            AppLogger.w(TAG, "allOrNull() failed: ${it.message}"); null
        }

    /** The names of merge outputs, or null when they cannot be read. Never throws (cancellation aside). */
    suspend fun mergedNamesOrNull(context: Context): Set<String>? =
        runCatchingSuspend { RecordingDatabase.get(context).mergePartDao().allMergedNames().toSet() }.getOrElse {
            AppLogger.w(TAG, "mergedNamesOrNull() failed: ${it.javaClass.simpleName}"); null
        }

    /** The row named [displayName] (null inside a success: no row), or a failure when the catalog cannot be read. */
    suspend fun findResult(context: Context, displayName: String): Result<RecordingEntry?> =
        runCatchingSuspend { dao(context).findByName(displayName) }

    /** All catalogued recordings, newest-first. Never throws (returns empty on failure). */
    suspend fun all(context: Context): List<RecordingEntry> =
        runCatching { dao(context).getAll() }.getOrElse {
            AppLogger.w(TAG, "all() failed: ${it.message}"); emptyList()
        }

    /**
     * Removes the recording (all copies) from the catalog, and with it any transcript.
     *
     * The transcript cascade is explicit because transcripts live in a separate database (see
     * [TranscriptCascade]); SQLite cannot do it for us.
     */
    suspend fun removeName(context: Context, displayName: String, reason: CascadeReason) {
        runCatching { dao(context).deleteByName(displayName) }
            .onFailure { AppLogger.w(TAG, "removeName('$displayName') failed: ${it.message}") }
        TranscriptCascade.deleteFor(context, listOf(displayName), reason)
    }

    /**
     * Drops the catalog row for [displayName] and **nothing else** — no transcript, no summary, no
     * note, no tag.
     *
     * The one caller is [TranscribeOnlyAudio], where the whole point is that the text survives the
     * audio: the user asked for a file to be transcribed and not kept, so the words are the thing
     * that must still be there afterwards. [removeName] would delete them, which is precisely the
     * cascade it exists to run.
     *
     * **Never use this for a user's delete.** A recording removed this way leaves a searchable
     * transcript of a private call behind it, which is more exposing than the audio it replaced —
     * the defect [TranscriptCascade] was written to prevent.
     */
    suspend fun forgetName(context: Context, displayName: String) {
        runCatching { dao(context).deleteByName(displayName) }
            .onFailure { AppLogger.w(TAG, "forgetName('$displayName') failed: ${it.message}") }
    }

    /**
     * Clears the single copy whose content URI is [uri] (device or Drive) from its row, then drops the
     * row if no copy remains. Mirrors a per-copy delete of a BOTH recording.
     *
     * @param reason why the data goes with the last copy, or null to forget the catalog row only and keep the transcript,
     *   summary, notes and tags (the rescan, and a Drive repair that has just parked the data). Required, so a caller states it.
     * @return the recording's name when this call took its LAST copy (so its sidecars can follow, C41), else null.
     */
    suspend fun removeCopyByUri(context: Context, uri: Uri, reason: CascadeReason?): String? {
        // Names whose last copy this call removes. Captured before deleteEmpty(), which is a bulk
        // delete and so cannot report what it dropped — and the transcript cascade needs to know.
        // This is the path the retention sweep takes (it deletes per copy, not by name).
        var orphaned = emptyList<String>()

        runCatching {
            val dao = dao(context)
            val s = uri.toString()
            val row = dao.findByUri(s) ?: return@runCatching
            if (row.localUri == s) dao.clearLocal(row.displayName)
            if (row.driveUri == s) dao.clearDrive(row.displayName)
            // Only the row this call emptied. Counting every copy-less row would also delete the transcript of
            // any other row that happened to be empty, which this call was never asked about.
            val after = dao.findByName(row.displayName)
            if (after != null && after.localUri == null && after.driveUri == null) orphaned = listOf(row.displayName)
            dao.deleteEmpty()
        }.onFailure { AppLogger.w(TAG, "removeCopyByUri($uri) failed: ${it.message}") }

        // A rescan forgets the row only (reason = null): data is deleted on a user's delete, never on a guess.
        if (reason != null) TranscriptCascade.deleteFor(context, orphaned, reason)
        return orphaned.firstOrNull()
    }

    /** Extensions of the files CallVault writes beside a recording; never recordings themselves. */
    private val SIDECAR_EXTENSIONS = setOf("md", "json")

    /**
     * Whether [displayName] is a sidecar file CallVault writes beside a recording (BabApps item 6).
     * Deliberately narrow, a sidecar extension and nothing else: a recording with an unusual extension
     * that the folder scan took for audio by its MIME type is never mistaken for one. Used both to keep
     * [markDrive] from cataloguing sidecars and to clean up the rows older versions created.
     */
    internal fun isSidecarFile(displayName: String): Boolean =
        displayName.substringAfterLast('.', "").lowercase() in SIDECAR_EXTENSIONS

    /**
     * One-time cleanup of the sidecar rows earlier versions created: removes them from the catalog only.
     * No transcript cascade ([forgetName] semantics) and no file is touched; the sidecar stays in the
     * folder and in Drive. Runs on every list load, so it asks the database only for names ending in a
     * sidecar extension (a LIKE query) instead of reading the whole catalog a second time. Returns how
     * many rows it removed.
     */
    suspend fun removeStaleSidecarRows(context: Context): Int = runCatching {
        val dao = dao(context)
        val stale = dao.sidecarNames().filter { isSidecarFile(it) }
        stale.forEach { dao.deleteByName(it) }
        if (stale.isNotEmpty()) AppLogger.i(TAG, "Removed ${stale.size} sidecar file(s) from the recordings catalog.")
        stale.size
    }.getOrElse {
        AppLogger.w(TAG, "removeStaleSidecarRows failed: ${it.message}"); 0
    }

    /**
     * One batch of the catalog seed ([CatalogSeedWorker], G16 §3.3): inserts [rows] with insert-ignore, so a name already catalogued
     * (a call recorded after a recreate, a row from an earlier batch of a resumed seed) is kept as it is; annotates the Drive copy of a
     * row that has none. Returns the names it newly inserted.
     *
     * Only those names go on G01's sidecar queue (round 2, M1): an existing row is never re-flagged, so a resumed or repeated seed
     * costs no sidecar reads. The queue lives in transcripts.db, so it cannot share the insert's transaction; it is written FIRST, for
     * the names absent before the insert. A kill between the two leaves names queued and not yet inserted (inserted by the next run,
     * harmless), never inserted and not queued (their stars and tags would never be adopted). Throws on a database failure; the run then
     * ends and is retried.
     */
    internal suspend fun seedBatch(context: Context, input: List<RecordingEntry>): List<String> {
        if (input.isEmpty()) return emptyList()
        val db = RecordingDatabase.get(context)
        // A device file the own-publish ledger names is an own call whose catalog write failed: UNKNOWN, never FOUND (G16 §4.2). An
        // unreadable ledger leaves FOUND (foreign: not uploaded without the switch, never moved), the safe direction.
        val ledger = OwnPublishLedger.hashedNames(context).orEmpty()
        val rows = input.map { r ->
            if (r.origin == RecordingOrigin.FOUND && OwnPublishLedger.hashOf(r.displayName) in ledger) r.copy(origin = RecordingOrigin.UNKNOWN) else r
        }
        val absent = rows.map { it.displayName }.distinct().let { names -> names - db.recordingDao().existingNames(names).toSet() }
        UserDataReconciler.enqueue(context, absent)
        return db.withTransaction {
            val dao = db.recordingDao()
            val ids = dao.insertSeed(rows)
            for (r in rows) {
                val drive = r.driveUri ?: continue
                dao.annotateDriveIfAbsent(r.displayName, drive, r.driveSizeBytes)
            }
            rows.filterIndexed { i, _ -> ids.getOrNull(i)?.let { it != -1L } == true }.map { it.displayName }
        }
    }
}
