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
import android.provider.DocumentsContract
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.DocumentProbe
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrashFileLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * PART A owns this file. The phone trash folder: `<device folder>/.CallVault trash/` with a `.nomedia` inside.
 *
 * Every move is DocumentsContract.moveDocument on the same provider: no second copy, no extra space. A provider that cannot move,
 * refuses, or would land the file on a same-named one is [MoveResult.MarkInPlace]; never copy-then-delete (F4, F5). Every provider
 * call is bounded ([DocumentProbe.bounded]); a timeout is [MoveResult.Unknown], and the caller's journal lets the drain find where
 * the file ended up (F1, F2).
 */
object TrashFolder {

    const val NAME = ".CallVault trash"
    const val NOMEDIA = ".nomedia"
    private const val NOMEDIA_MIME = "application/octet-stream"

    /** Placement of a move: where the file now is, or why it stayed. */
    sealed interface MoveResult {
        data class Moved(val newUri: Uri) : MoveResult
        /** The provider cannot move (no FLAG_SUPPORTS_MOVE, or it refused), or the folder could not be made: mark in place (F4, F5). */
        data object MarkInPlace : MoveResult
        /** No answer: the journal stays MOVING and the drain retries (F1). */
        data object Unknown : MoveResult
    }

    /**
     * The trash folder's document URI under [deviceTreeUri], creating it and its `.nomedia` when absent. Null when it cannot be
     * made (read-only tree, full disk) or the tree cannot be listed (a second folder is never made beside one we could not see):
     * the caller marks in place.
     */
    suspend fun ensure(context: Context, deviceTreeUri: Uri): Uri? = ensure(context, deviceTreeUri, TrashListings(context))

    /** [ensure] with one batch's listings (review M1). */
    internal suspend fun ensure(context: Context, deviceTreeUri: Uri, listings: TrashListings): Uri? = withContext(Dispatchers.IO) {
        val root = TrashDocs.treeRoot(deviceTreeUri) ?: return@withContext null
        val listed = listings.children(root) ?: return@withContext null.also { log(context, TrashFileLines.FOLDER_NOT_LISTED) }
        val folder = listed.byName[NAME]
            ?: (create(context, root, DocumentsContract.Document.MIME_TYPE_DIR, NAME) ?: return@withContext null).also { listings.created(root, NAME, it) }
        ensureNomedia(context, folder, listings)
        folder
    }

    /** The `.nomedia` is a courtesy to media apps (the dot-name already hides the folder): failing to make it never stops a trash. */
    private fun ensureNomedia(context: Context, folder: Uri, listings: TrashListings) {
        val inside = listings.children(folder) ?: return
        if (NOMEDIA !in inside.byName && create(context, folder, NOMEDIA_MIME, NOMEDIA) == null) log(context, TrashFileLines.NOMEDIA_NOT_MADE)
    }

    private fun create(context: Context, parent: Uri, mime: String, name: String): Uri? =
        when (val r = DocumentProbe.bounded(context, parent.authority.orEmpty()) { DocumentsContract.createDocument(context.contentResolver, parent, mime, name) }) {
            is DocumentProbe.Bounded.Value -> r.value ?: null.also { log(context, TrashFileLines.FOLDER_NOT_MADE) }
            is DocumentProbe.Bounded.Failed -> null.also { failure(context, r.failure) }
        }

    /** Moves [documentUri] from [parentUri] into [trashFolderUri]. Bounded (DocumentProbe's timeout); a timeout is [MoveResult.Unknown]. */
    suspend fun moveIn(context: Context, documentUri: Uri, parentUri: Uri, trashFolderUri: Uri): MoveResult =
        moveIn(context, documentUri, parentUri, trashFolderUri, TrashListings(context))

    internal suspend fun moveIn(context: Context, documentUri: Uri, parentUri: Uri, trashFolderUri: Uri, listings: TrashListings): MoveResult =
        move(context, documentUri, parentUri, trashFolderUri, listings)

    /** Moves [documentUri] back from [trashFolderUri] to [parentUri]. */
    suspend fun moveOut(context: Context, documentUri: Uri, trashFolderUri: Uri, parentUri: Uri): MoveResult =
        moveOut(context, documentUri, trashFolderUri, parentUri, TrashListings(context))

    internal suspend fun moveOut(context: Context, documentUri: Uri, trashFolderUri: Uri, parentUri: Uri, listings: TrashListings): MoveResult =
        move(context, documentUri, trashFolderUri, parentUri, listings)

    private suspend fun move(context: Context, documentUri: Uri, from: Uri, to: Uri, listings: TrashListings): MoveResult = withContext(Dispatchers.IO) {
        val doc = when (val m = TrashDocs.meta(context, documentUri)) {
            is TrashDocs.Meta.Present -> m
            TrashDocs.Meta.Missing, TrashDocs.Meta.Unknown -> return@withContext MoveResult.Unknown
        }
        if (!doc.supportsMove || from.authority != to.authority) return@withContext MoveResult.MarkInPlace.also { log(context, TrashFileLines.MOVE_UNSUPPORTED) }
        // A same-named file at the target would make the provider pick another name (or refuse): never land on, or beside, another file.
        val target = listings.children(to) ?: return@withContext MoveResult.Unknown
        if (doc.name == null || doc.name in target.byName) return@withContext MoveResult.MarkInPlace.also { log(context, TrashFileLines.MOVE_NAME_TAKEN) }
        when (val r = DocumentProbe.bounded(context, documentUri.authority.orEmpty()) { DocumentsContract.moveDocument(context.contentResolver, documentUri, from, to) }) {
            is DocumentProbe.Bounded.Value -> r.value?.let { MoveResult.Moved(it).also { _ -> listings.moved(from, to, doc.name, it) } }
                ?: MoveResult.MarkInPlace.also { log(context, TrashFileLines.MOVE_REFUSED) }
            is DocumentProbe.Bounded.Failed -> failed(context, documentUri, r.failure)
        }
    }

    /**
     * A move that threw. moveDocument rethrows a provider's RuntimeException (targetSdk >= O): a refusal (SecurityException,
     * UnsupportedOperationException, IllegalStateException, IllegalArgumentException) is [MoveResult.MarkInPlace] only while the
     * document still answers PRESENT where it was; a FileNotFoundException, a timeout or any doubt is [MoveResult.Unknown] (the move
     * may have happened; the journal and the drain decide).
     */
    private fun failed(context: Context, documentUri: Uri, e: Throwable?): MoveResult {
        failure(context, e)
        if (e !is RuntimeException) return MoveResult.Unknown
        return if (TrashDocs.meta(context, documentUri) is TrashDocs.Meta.Present) MoveResult.MarkInPlace.also { log(context, TrashFileLines.MOVE_REFUSED) }
        else MoveResult.Unknown
    }

    private fun log(context: Context, line: TrashFileLines) {
        runCatching { CallEndLog.record(context, SafeLine.of(line)) }
    }

    private fun failure(context: Context, e: Throwable?) {
        runCatching {
            CallEndLog.record(context, if (e != null) SafeLine.of(TrashFileLines.PROVIDER_FAILED, Arg.cls(e)) else SafeLine.of(TrashFileLines.PROVIDER_NO_ANSWER))
        }
    }
}
