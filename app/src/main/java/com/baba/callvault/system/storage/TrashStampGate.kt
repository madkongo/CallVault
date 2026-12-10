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
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TrashKind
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
    enum class Reader { RETENTION, COPY, SWEEP, RESCAN, SEED, RECONCILE }

    enum class Verdict { NOT_TRASHED, TRASHED, UNKNOWN }

    /** See the class comment. [stamp] runs inside the delete lock, so it must not take it (it is a catalog write, no provider I/O). */
    suspend fun stampUnlessTrashed(
        context: Context, reader: Reader, name: String, driveUri: Uri, driveSize: Long, driveMtime: Long, stamp: suspend () -> Unit,
    ): Verdict = RecordingDeleter.withDeleteLock {
        val snapshot = TrashedKeys.snapshotOrNull(context)
        when {
            snapshot == null -> {
                unknown(context, reader)
                Verdict.UNKNOWN
            }
            !snapshot.holdsName(name) -> {
                stamp()
                Verdict.NOT_TRASHED
            }
            runCatchingSuspend { addDriveCopy(context, name, driveUri, driveSize, driveMtime) }
                .onFailure { AppLogger.w(TAG, "Could not add a landed upload to its trash entry: ${it.javaClass.simpleName}") }
                .isSuccess -> Verdict.TRASHED
            else -> {
                unknown(context, reader)
                Verdict.UNKNOWN
            }
        }
    }

    /** The always-on line for a reader that could not read the trash this time. */
    fun unknown(context: Context, reader: Reader) = record(context, SafeLine.of(TrashRouteLines.READER_UNKNOWN, Arg.code(reader)))

    /** The always-on line for a reader that left [count] trashed items alone (nothing when 0). */
    fun skipped(context: Context, reader: Reader, count: Int) {
        if (count > 0) record(context, SafeLine.of(TrashRouteLines.READER_SKIPPED, Arg.code(reader), Arg.count(count)))
    }

    /**
     * Records [driveUri] on [name]'s recording entry, with Drive's own size and time (none when Drive reported none, so part A's
     * identity check finds nothing to match and keeps the file). An entry that already holds another Drive document keeps it; the new
     * one stays untracked (said always-on). Called with the delete lock held.
     */
    private suspend fun addDriveCopy(context: Context, name: String, driveUri: Uri, driveSize: Long, driveMtime: Long) {
        val store = RoomTrashStore(TranscriptDatabase.get(context))
        // The upload belongs to the newest trash of the name (the one that hid it while the copy ran).
        val entry = store.entriesFor(name).filter { it.kind == TrashKind.RECORDING }.maxByOrNull { it.trashedAt } ?: error("the trash entry is gone")
        val held = entry.driveUri
        when {
            held == null -> {
                store.put(entry.copy(driveUri = driveUri.toString(), driveSize = driveSize.takeIf { it > 0L }, driveModified = driveMtime.takeIf { it > 0L }))
                record(context, SafeLine.of(TrashRouteLines.UPLOAD_ADDED_TO_TRASH))
            }
            RecordingDeleter.keyOf(Uri.parse(held)) == RecordingDeleter.keyOf(driveUri) -> Unit
            else -> record(context, SafeLine.of(TrashRouteLines.UPLOAD_EXTRA_DRIVE_COPY))
        }
    }

    private fun record(context: Context, line: SafeLine) {
        AppLogger.i(TAG, line.render())
        runCatching { DriveCopyJournal.record(context, line) }
    }
}
