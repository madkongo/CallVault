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
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.db.LocalPlacement
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashState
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

    /**
     * IN_TRASH and RESTORING restore. MOVING (a trash whose move did not answer, review M2) restores too: the copy is looked for in both
     * folders first, so it goes back from wherever it is. EMPTYING and UNRECOGNISED: unknown, which keeps.
     */
    suspend fun restore(e: TrashEntry, listings: TrashListings = TrashListings(context)): RestoreResult = when (e.state) {
        TrashState.IN_TRASH, TrashState.RESTORING, TrashState.MOVING -> run(e, listings)
        else -> RestoreResult.Unknown // another step is running on it, or this build does not know the state: unknown means keep
    }.also { log.line(SafeLine.of(TrashFileLines.RESTORED, Arg.code(TrashOp.RESTORE), Arg.code(codeOf(it)))) }

    private suspend fun run(found: TrashEntry, listings: TrashListings): RestoreResult {
        val key = found.key()
        val existing = runCatchingSuspend { catalog().findByName(found.displayName) }.getOrElse { log.line(SafeLine.of(TrashFileLines.CATALOG_FAILED, Arg.cls(it))); return RestoreResult.Unknown }
        // F10: the name is in the library again, holding none of this entry's copies (a new file, a merge). A row that holds our Drive copy
        // is the rollback case, and a row of a partial trash (U9) kept the Drive copy: the phone copy goes back on it.
        if (existing != null && found.hidesName && !holdsOurCopy(existing, found)) return RestoreResult.NameTaken
        // Review H2: a phone copy missing where the entry says is looked for in BOTH folders before anything is decided.
        val (e, localMeta) = whereNow(found, listings) ?: return RestoreResult.Unknown
        val local = e.currentLocalUri()?.let(Uri::parse)
        val drive = e.driveUri?.let(Uri::parse)
        val driveMeta = drive?.let { TrashDocs.meta(context, it) }
        if (localMeta == TrashDocs.Meta.Unknown) return unreachableOrUnknown(local)
        if (driveMeta == TrashDocs.Meta.Unknown) return unreachableOrUnknown(drive)
        // Review M2: no phone copy and no Drive copy left (the low-space step took the only phone copy, or it went outside the app),
        // and no library row to put anything back on: there is no call to restore. Said so, and the entry stays in the trash (a
        // RESTORING one goes back to IN_TRASH, so the drain does not try again forever).
        if (existing == null && localMeta.isGoneOrNone() && driveMeta.isGoneOrNone()) {
            if (e.state == TrashState.RESTORING) runCatchingSuspend { store.setState(key, TrashState.IN_TRASH, clock()) }
                .onFailure { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))) }
            return RestoreResult.FilesGone
        }
        if (e.state != TrashState.RESTORING && !runCatchingSuspend { store.setState(key, TrashState.RESTORING, clock()) }.getOrDefault(false)) return RestoreResult.NotInTrash
        val back = when (val r = moveBack(e, localMeta, listings)) {
            is Back.Ok -> r.entry
            // The file is verifiably still in the trash: the entry is IN_TRASH again. Unknown: it stays RESTORING, which nothing empties,
            // and the drain looks again.
            is Back.Stop -> return r.result.also { if (!r.keepJournal) runCatchingSuspend { store.setState(key, TrashState.IN_TRASH, clock()) } }
        }
        if (back != found) runCatchingSuspend { store.put(back) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return RestoreResult.Unknown }
        val driveHere = driveMeta is TrashDocs.Meta.Present
        val row = rowFor(back, existing, driveHere)
        if (row != null) runCatchingSuspend { catalog().upsert(row) }.getOrElse { log.line(SafeLine.of(TrashFileLines.CATALOG_FAILED, Arg.cls(it))); return RestoreResult.Unknown }
        // Review M4: the entry goes FIRST, so the name is no longer hidden when the ledger is made dirty (a backfill running between the
        // two would otherwise drop the new dirty rows again). A failed removal stays RESTORING: the drain finishes it.
        runCatchingSuspend { store.remove(key) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return RestoreResult.Unknown }
        TrashRedirty.run(context, e.displayName, clock())
        return RestoreResult.Restored(driveCopyGone = drive != null && driveMeta == TrashDocs.Meta.Missing)
    }

    private sealed interface Back {
        data class Ok(val entry: TrashEntry) : Back
        /** [keepJournal]: the file's place is unknown, so the entry stays RESTORING (never IN_TRASH, which an empty could take). */
        data class Stop(val result: RestoreResult, val keepJournal: Boolean = false) : Back
    }

    /**
     * The entry as it is on disk now, with its phone copy's state. A copy MISSING where the entry says is looked for in the trash folder
     * and the parent: found in one of them, the entry points there; gone from both (both listed): no phone copy. Null: unknown.
     */
    private fun whereNow(e: TrashEntry, listings: TrashListings): Pair<TrashEntry, TrashDocs.Meta?>? {
        val local = e.currentLocalUri()?.let(Uri::parse) ?: return e to null
        val meta = TrashDocs.meta(context, local)
        if (meta != TrashDocs.Meta.Missing) return e to meta
        return when (val w = listings.locate(e)) {
            is TrashListings.Where.InTrash -> e.copy(localPlacement = LocalPlacement.MOVED, trashLocalUri = w.uri.toString()) to w.meta
            is TrashListings.Where.InParent -> e.copy(localPlacement = LocalPlacement.MARKED, origLocalUri = w.uri.toString(), trashLocalUri = null) to w.meta
            TrashListings.Where.Gone -> e to TrashDocs.Meta.Missing
            TrashListings.Where.Unknown -> null
        }
    }

    /** The phone copy back where it was. The entry is rewritten so it points at the file's place now (MARKED = "at origLocalUri"). */
    private suspend fun moveBack(e: TrashEntry, localMeta: TrashDocs.Meta?, listings: TrashListings): Back {
        if (e.localPlacement != LocalPlacement.MOVED) {
            // Marked in place: the file never moved. Gone outside the app: nothing to put back on the row.
            return Back.Ok(if (localMeta == TrashDocs.Meta.Missing) e.copy(localPlacement = LocalPlacement.NONE, origLocalUri = null) else e)
        }
        if (localMeta == TrashDocs.Meta.Missing) return Back.Ok(e.copy(localPlacement = LocalPlacement.NONE, origLocalUri = null, trashLocalUri = null))
        val trashed = Uri.parse(e.trashLocalUri!!)
        val parent = e.localParentUri?.let(Uri::parse) ?: TrashDocs.treeRoot(trashed) ?: return Back.Stop(RestoreResult.Unknown)
        val folder = listings.trashFolderOf(parent) ?: return Back.Stop(unreachableOrUnknown(parent))
        val newUri = when (val r = TrashFolder.moveOut(context, trashed, folder, parent, listings)) {
            is TrashFolder.MoveResult.Moved -> r.newUri
            TrashFolder.MoveResult.MarkInPlace -> return Back.Stop(if (nameInFolder(parent, e.displayName, listings)) RestoreResult.NameTaken else RestoreResult.Unknown)
            // Review H2a: the rename may have landed late. Back in the parent: it moved. Still in the trash: it did not. Else unknown.
            TrashFolder.MoveResult.Unknown -> when (val w = listings.locate(e)) {
                is TrashListings.Where.InParent -> w.uri
                is TrashListings.Where.InTrash -> return Back.Stop(RestoreResult.Unknown) // still in the trash: IN_TRASH again is true
                TrashListings.Where.Gone, TrashListings.Where.Unknown -> return Back.Stop(RestoreResult.Unknown, keepJournal = true)
            }
        }
        var left = 0
        val sidecars = e.sidecarList().map { raw ->
            when (val r = TrashFolder.moveOut(context, Uri.parse(raw), folder, parent, listings)) {
                is TrashFolder.MoveResult.Moved -> r.newUri.toString()
                // Review M3: one that stayed in the trash folder is counted; the drain moves it back once its call is in the library
                // (TrashDrain.adoptOrphans), and never adopts it as an entry of its own that the timer would empty.
                else -> raw.also { if (TrashDocs.meta(context, Uri.parse(raw)) is TrashDocs.Meta.Present) left++ }
            }
        }
        if (left > 0) log.line(SafeLine.of(TrashFileLines.SIDECARS_LEFT_ON_RESTORE, Arg.count(left)))
        return Back.Ok(e.copy(localPlacement = LocalPlacement.MARKED, origLocalUri = newUri.toString(), trashLocalUri = null, sidecarUris = TrashEntry.joinSidecars(sidecars)))
    }

    private fun TrashDocs.Meta?.isGoneOrNone() = this == null || this == TrashDocs.Meta.Missing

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

    private fun holdsOurCopy(row: RecordingEntry, e: TrashEntry): Boolean {
        val ours = listOfNotNull(e.driveUri, e.origLocalUri).map { RecordingDeleter.keyOf(Uri.parse(it)) }.toSet()
        return listOfNotNull(row.driveUri, row.localUri).any { RecordingDeleter.keyOf(Uri.parse(it)) in ours }
    }

    /** F9: a copy that does not answer in a tree the app no longer holds is "can't reach the old folder"; otherwise plain unknown. */
    private fun unreachableOrUnknown(uri: Uri?): RestoreResult =
        if (uri != null && !TrashDocs.holdsGrant(context, uri)) RestoreResult.FolderUnreachable else RestoreResult.Unknown

    private fun nameInFolder(folder: Uri, name: String, listings: TrashListings) = listings.fresh(folder)?.byName?.containsKey(name) == true

    private fun catalog() = RecordingDatabase.get(context).recordingDao()

    companion object {
        fun codeOf(r: RestoreResult): TrashOp = when (r) {
            is RestoreResult.Restored -> if (r.driveCopyGone) TrashOp.RESTORED_DRIVE_GONE else TrashOp.RESTORED
            RestoreResult.NameTaken -> TrashOp.NAME_TAKEN
            RestoreResult.NewerText -> TrashOp.NEWER_TEXT
            RestoreResult.FolderUnreachable -> TrashOp.FOLDER_UNREACHABLE
            RestoreResult.Unknown -> TrashOp.UNKNOWN
            RestoreResult.NotInTrash -> TrashOp.NOT_IN_TRASH
            RestoreResult.FilesGone -> TrashOp.FILES_GONE
        }
    }
}
