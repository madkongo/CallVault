/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.data.trash.RoomTrashStore
import com.baba.callvault.data.trash.TrashedKeys
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrashRouteLines

/**
 * #539 F7 and A5 (part B): an upload that lands for a call the user moved to the trash must not put the call back in the library.
 * `RecordingCatalog.markDrive` re-creates a dropped catalog row, so every Drive stamp of the copy worker and the sync sweep goes
 * through [stampUnlessTrashed]: under the one delete lock (so a trash never runs between the check and the stamp), a trashed name gets
 * the landed Drive document added to its trash entry instead, and the phone copy is not deleted. A trash that cannot be read stamps
 * nothing and deletes nothing (unknown means keep): the document stays untracked in the Drive folder and the next sweep decides.
 */
internal object TrashStampGate {

    private const val TAG = "CV:TrashStampGate"

    /** Which reader is talking, for the always-on line. */
    enum class Reader { RETENTION, COPY, SWEEP, RESCAN, SEED, RECONCILE, MOVE, GONE }

    /** [BUSY]: a merge or un-merge holds the call (BabApps #582); nothing was stamped, so the landed document is found again by name at the next copy. */
    enum class Verdict { NOT_TRASHED, TRASHED, UNKNOWN, BUSY }

    /** See the class comment. [stamp] runs inside the delete lock, so it must not take it (it is a catalog write, no provider I/O). */
    suspend fun stampUnlessTrashed(
        context: Context, reader: Reader, name: String, driveUri: Uri, driveSize: Long, driveMtime: Long, sourceUri: Uri?,
        /** BabApps #582: the caller's upload lease (a STAMP passes a draining claim only with it). */
        lease: UploadLeases.Lease? = null,
        /** The stamp; a [RecordingCatalog.StampResult] other than STAMPED (held, or a hidden merge part) is read as [Verdict.BUSY] (D15). */
        stamp: suspend () -> Any?,
    ): Verdict = RecordingDeleter.withDeleteLock {
        val snapshot = TrashedKeys.snapshotOrNull(context)
        when {
            // Asked inside the lock a merge or un-merge takes its claim through, so the answer cannot go stale before the stamp.
            com.baba.callvault.data.merge.MergeGuard.refuse(context, name, com.baba.callvault.data.merge.MergeGuard.Act.STAMP, lease) -> Verdict.BUSY
            snapshot == null -> {
                unknown(context, reader)
                Verdict.UNKNOWN
            }
            !snapshot.holdsName(name) -> {
                val stamped = stamp()
                if (stamped is com.baba.callvault.data.recordings.RecordingCatalog.StampResult &&
                    stamped != com.baba.callvault.data.recordings.RecordingCatalog.StampResult.STAMPED
                ) Verdict.BUSY else Verdict.NOT_TRASHED
            }
            runCatchingSuspend { addDriveCopy(context, name, sourceUri, driveUri, driveSize, driveMtime) }
                .onFailure { AppLogger.w(TAG, "Could not add a landed upload to its trash entry: ${it.javaClass.simpleName}") }
                .isSuccess -> Verdict.TRASHED
            else -> {
                unknown(context, reader)
                Verdict.UNKNOWN
            }
        }
    }

    /**
     * Runs [delete] (an automatic delete of [name]'s copy at [uri]) inside the delete lock, after re-reading the trash there: a trash
     * that ran since the caller's start snapshot wins. Null when it was not run: the call is in the trash, or the trash could not be
     * read (unknown means keep). [delete] must not take the delete lock itself.
     */
    suspend fun deleteUnlessTrashed(context: Context, reader: Reader, name: String, uri: Uri?, delete: suspend () -> Boolean): Boolean? =
        RecordingDeleter.withDeleteLock {
            val snapshot = TrashedKeys.snapshotOrNull(context)
            when {
                snapshot == null -> { unknown(context, reader); null }
                snapshot.holdsName(name) || (uri != null && snapshot.holdsDocument(uri)) -> null
                else -> delete()
            }
        }

    /** The always-on line for a reader that could not read the trash this time. */
    fun unknown(context: Context, reader: Reader) = record(context, SafeLine.of(TrashRouteLines.READER_UNKNOWN, Arg.code(reader)))

    /** The always-on line for a reader that left [count] trashed items alone (nothing when 0). */
    fun skipped(context: Context, reader: Reader, count: Int) {
        if (count > 0) record(context, SafeLine.of(TrashRouteLines.READER_SKIPPED, Arg.code(reader), Arg.count(count)))
    }

    /**
     * The rows of a seed [batch] that may be written (#539): none of a call in the trash (by name or by a document it holds), and
     * none that is a Drive-only leftover of a call emptied for good (review M6: an upload that landed untracked while the trash was
     * unreadable, from before the empty, is never seeded back as a new call). What is left out is said always-on.
     */
    fun seedable(context: Context, trash: TrashedKeys.Snapshot, batch: List<RecordingEntry>): List<RecordingEntry> {
        fun held(uri: String?) = uri != null && trash.holdsDocument(Uri.parse(uri))
        val (notTrashed, left) = batch.partition { !trash.holdsName(it.displayName) && !held(it.localUri) && !held(it.driveUri) }
        val (kept, emptied) = notTrashed.partition { it.localUri != null || it.driveUri == null || !trash.emptiedBefore(it.displayName, it.lastModified) }
        skipped(context, Reader.SEED, left.size)
        emptiedNotReadopted(context, Reader.SEED, emptied.size)
        return kept
    }

    /** Review M6: [count] Drive documents of calls emptied for good were left out of the library by [reader]. */
    fun emptiedNotReadopted(context: Context, reader: Reader, count: Int) {
        if (count > 0) record(context, SafeLine.of(TrashRouteLines.EMPTIED_NOT_READOPTED, Arg.code(reader), Arg.count(count)))
    }

    /**
     * Records [driveUri] on the ONE recording entry of [name] whose phone copy is [sourceUri] (its original or trash-folder document),
     * with Drive's own size and time (none when Drive reported none, so part A's identity check finds nothing to match and keeps the
     * file). Review M1: never "the newest entry of the name" (a new call under a trashed name must not have its upload emptied with
     * the old one), and only an entry settled IN_TRASH, re-read and written in one transaction so it cannot undo a state step part A
     * took meanwhile. No match, an entry not settled, or one that already holds another Drive document: the new document stays
     * untracked (said always-on). Called with the delete lock held.
     */
    private suspend fun addDriveCopy(context: Context, name: String, sourceUri: Uri?, driveUri: Uri, driveSize: Long, driveMtime: Long) {
        val store = RoomTrashStore(TranscriptDatabase.get(context))
        val line = store.inTransaction {
            val source = sourceUri?.let { RecordingDeleter.keyOf(it) }
            fun isSource(uri: String?) = uri != null && source != null && RecordingDeleter.keyOf(Uri.parse(uri)) == source
            val entry = store.entriesFor(name).firstOrNull {
                it.kind == TrashKind.RECORDING && (isSource(it.origLocalUri) || isSource(it.trashLocalUri))
            }
            val held = entry?.driveUri
            when {
                entry == null || entry.state != TrashState.IN_TRASH -> TrashRouteLines.UPLOAD_NOT_ATTACHED
                held == null -> {
                    store.put(entry.copy(driveUri = driveUri.toString(), driveSize = driveSize.takeIf { it > 0L }, driveModified = driveMtime.takeIf { it > 0L }))
                    TrashRouteLines.UPLOAD_ADDED_TO_TRASH
                }
                RecordingDeleter.keyOf(Uri.parse(held)) == RecordingDeleter.keyOf(driveUri) -> null
                else -> TrashRouteLines.UPLOAD_EXTRA_DRIVE_COPY
            }
        }
        line?.let { record(context, SafeLine.of(it)) }
    }

    private fun record(context: Context, line: SafeLine) {
        AppLogger.i(TAG, line.render())
        runCatching { DriveCopyJournal.record(context, line) }
    }
}
