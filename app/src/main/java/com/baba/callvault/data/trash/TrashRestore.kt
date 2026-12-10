/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import androidx.work.ExistingWorkPolicy
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.db.LocalPlacement
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.data.userdata.UserDataStore
import com.baba.callvault.system.interop.TextSidecarRefresh
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrashFileLines

/**
 * The restore of a RECORDING entry (#539 part A; F6, F9, F10, F11). Runs INSIDE [RecordingDeleter.withDeleteLock].
 *
 * Every copy is read before anything moves (an unknown copy changes nothing). The entry is journalled RESTORING, the phone copy and
 * its sidecars move back, the entry is journalled again with where the file now is, the catalog row is re-created (or the copy put back
 * on the row that kept the Drive copy, U9), the user-data ledger and the `.md` are marked dirty again (contracts note 7: the backfill
 * dropped the dirty ledger rows of a hidden name), and the entry goes. [resume] finishes a RESTORING entry after a process death.
 */
internal class TrashRestore(private val context: Context, private val store: TrashStore, private val clock: () -> Long) {

    private val log = TrashLog(context)

    suspend fun restore(e: TrashEntry): RestoreResult = when (e.state) {
        TrashState.IN_TRASH, TrashState.RESTORING -> run(e)
        else -> RestoreResult.Unknown // another step is running on it, or this build does not know the state: unknown means keep
    }.also { log.line(SafeLine.of(TrashFileLines.RESTORED, Arg.code(TrashOp.RESTORE), Arg.code(codeOf(it)))) }

    private suspend fun run(e: TrashEntry): RestoreResult {
        val key = TrashKey(e.displayName, e.kind)
        val existing = runCatchingSuspend { catalog().findByName(e.displayName) }.getOrElse { log.line(SafeLine.of(TrashFileLines.CATALOG_FAILED, Arg.cls(it))); return RestoreResult.Unknown }
        // F10: the name is in the library again, holding none of this entry's copies (a new file, a merge). A row that holds our Drive copy
        // is the rollback case, and a row of a partial trash (U9) kept the Drive copy: the phone copy goes back on it.
        if (existing != null && e.hidesName && !holdsOurCopy(existing, e)) return RestoreResult.NameTaken
        val local = e.currentLocalUri()?.let(Uri::parse)
        val localMeta = local?.let { TrashDocs.meta(context, it) }
        val drive = e.driveUri?.let(Uri::parse)
        val driveMeta = drive?.let { TrashDocs.meta(context, it) }
        if (localMeta == TrashDocs.Meta.Unknown) return unreachableOrUnknown(local)
        if (driveMeta == TrashDocs.Meta.Unknown) return unreachableOrUnknown(drive)
        if (e.state != TrashState.RESTORING && !runCatchingSuspend { store.setState(key, TrashState.RESTORING, clock()) }.getOrDefault(false)) return RestoreResult.NotInTrash
        val back = when (val r = moveBack(e, localMeta)) {
            is Back.Ok -> r.entry
            is Back.Stop -> return r.result.also { runCatchingSuspend { store.setState(key, TrashState.IN_TRASH, clock()) } }
        }
        if (back != e) runCatchingSuspend { store.put(back) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return RestoreResult.Unknown }
        val driveHere = driveMeta is TrashDocs.Meta.Present
        val row = rowFor(back, existing, driveHere)
        if (row != null) runCatchingSuspend { catalog().upsert(row) }.getOrElse { log.line(SafeLine.of(TrashFileLines.CATALOG_FAILED, Arg.cls(it))); return RestoreResult.Unknown }
        redirty(e.displayName)
        runCatchingSuspend { store.remove(key) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))) }
        return RestoreResult.Restored(driveCopyGone = drive != null && driveMeta == TrashDocs.Meta.Missing)
    }

    private sealed interface Back {
        data class Ok(val entry: TrashEntry) : Back
        data class Stop(val result: RestoreResult) : Back
    }

    /** The phone copy back where it was. The entry is rewritten so it points at the file's place now (MARKED = "at origLocalUri"). */
    private suspend fun moveBack(e: TrashEntry, localMeta: TrashDocs.Meta?): Back {
        if (e.localPlacement != LocalPlacement.MOVED) {
            // Marked in place: the file never moved. Gone outside the app: nothing to put back on the row.
            return Back.Ok(if (localMeta == TrashDocs.Meta.Missing) e.copy(localPlacement = LocalPlacement.NONE, origLocalUri = null) else e)
        }
        if (localMeta == TrashDocs.Meta.Missing) return Back.Ok(e.copy(localPlacement = LocalPlacement.NONE, origLocalUri = null, trashLocalUri = null))
        val trashed = Uri.parse(e.trashLocalUri!!)
        val parent = e.localParentUri?.let(Uri::parse) ?: TrashDocs.treeRoot(trashed) ?: return Back.Stop(RestoreResult.Unknown)
        val folder = TrashDocs.children(context, parent)?.byName?.get(TrashFolder.NAME) ?: return Back.Stop(unreachableOrUnknown(parent))
        val newUri = when (val r = TrashFolder.moveOut(context, trashed, folder, parent)) {
            is TrashFolder.MoveResult.Moved -> r.newUri
            TrashFolder.MoveResult.MarkInPlace -> return Back.Stop(if (nameInFolder(parent, e.displayName)) RestoreResult.NameTaken else RestoreResult.Unknown)
            TrashFolder.MoveResult.Unknown -> return Back.Stop(RestoreResult.Unknown)
        }
        val sidecars = e.sidecarList().map { raw ->
            when (val r = TrashFolder.moveOut(context, Uri.parse(raw), folder, parent)) {
                is TrashFolder.MoveResult.Moved -> r.newUri.toString()
                else -> raw // one that stayed in the trash folder (or was never moved) is left where it is
            }
        }
        return Back.Ok(e.copy(localPlacement = LocalPlacement.MARKED, origLocalUri = newUri.toString(), trashLocalUri = null, sidecarUris = TrashEntry.joinSidecars(sidecars)))
    }

    /** The row to write: the kept one with its phone copy back (U9, rollback), or the saved one with the copies that are still there. */
    private fun rowFor(e: TrashEntry, existing: RecordingEntry?, driveHere: Boolean): RecordingEntry? {
        val local = e.currentLocalUri()
        if (existing != null) {
            return if (local == null || existing.localUri != null) null
            else existing.copy(localUri = local, localSizeBytes = e.localSize ?: existing.localSizeBytes)
        }
        val drive = e.driveUri?.takeIf { driveHere }
        if (local == null && drive == null) return null // nothing left to list: the data is un-hidden, there is no file to show
        val saved = TrashCatalogRow.decode(e.catalogJson)
            ?: RecordingEntry(e.displayName, lastModified = e.localModified ?: e.driveModified ?: 0L, origin = RecordingOrigin.UNKNOWN)
        return saved.copy(
            localUri = local, localSizeBytes = if (local != null) saved.localSizeBytes ?: e.localSize else null,
            driveUri = drive, driveSizeBytes = if (drive != null) saved.driveSizeBytes ?: e.driveSize else null,
        )
    }

    /** Contracts note 7: a hidden name's dirty ledger rows were dropped by the backfill; the restore makes the sidecars catch up. */
    private suspend fun redirty(name: String) {
        runCatchingSuspend {
            val db = TranscriptDatabase.get(context)
            val now = clock()
            db.withTransaction {
                db.userSyncDao().ensureDirty(name, now)
                db.textDeleteDao().markDirty(name, now)
            }
        }.onFailure { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return }
        UserDataStore.requestWrite(context)
        runCatchingSuspend { TextSidecarRefresh.enqueue(context, ExistingWorkPolicy.APPEND_OR_REPLACE) }.onFailure { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))) }
    }

    private fun holdsOurCopy(row: RecordingEntry, e: TrashEntry): Boolean {
        val ours = listOfNotNull(e.driveUri, e.origLocalUri).map { RecordingDeleter.keyOf(Uri.parse(it)) }.toSet()
        return listOfNotNull(row.driveUri, row.localUri).any { RecordingDeleter.keyOf(Uri.parse(it)) in ours }
    }

    /** F9: a copy that does not answer in a tree the app no longer holds is "can't reach the old folder"; otherwise plain unknown. */
    private fun unreachableOrUnknown(uri: Uri?): RestoreResult =
        if (uri != null && !TrashDocs.holdsGrant(context, uri)) RestoreResult.FolderUnreachable else RestoreResult.Unknown

    private fun nameInFolder(folder: Uri, name: String) = TrashDocs.children(context, folder)?.byName?.containsKey(name) == true

    private fun catalog() = RecordingDatabase.get(context).recordingDao()

    companion object {
        fun codeOf(r: RestoreResult): TrashOp = when (r) {
            is RestoreResult.Restored -> if (r.driveCopyGone) TrashOp.RESTORED_DRIVE_GONE else TrashOp.RESTORED
            RestoreResult.NameTaken -> TrashOp.NAME_TAKEN
            RestoreResult.NewerText -> TrashOp.NEWER_TEXT
            RestoreResult.FolderUnreachable -> TrashOp.FOLDER_UNREACHABLE
            RestoreResult.Unknown -> TrashOp.UNKNOWN
            RestoreResult.NotInTrash -> TrashOp.NOT_IN_TRASH
        }
    }
}
