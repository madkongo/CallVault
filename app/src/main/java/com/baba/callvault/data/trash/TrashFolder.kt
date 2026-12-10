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

/**
 * PART A owns this file. The phone trash folder: `<device folder>/.CallVault trash/` with a `.nomedia` inside.
 */
object TrashFolder {

    const val NAME = ".CallVault trash"
    const val NOMEDIA = ".nomedia"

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
     * made (read-only tree, full disk): the caller marks in place.
     */
    suspend fun ensure(context: Context, deviceTreeUri: Uri): Uri? =
        throw NotImplementedError("#539 part A: TrashFolder.ensure")

    /** Moves [documentUri] from [parentUri] into [trashFolderUri]. Bounded (DocumentProbe's timeout); a timeout is [MoveResult.Unknown]. */
    suspend fun moveIn(context: Context, documentUri: Uri, parentUri: Uri, trashFolderUri: Uri): MoveResult =
        throw NotImplementedError("#539 part A: TrashFolder.moveIn")

    /** Moves [documentUri] back from [trashFolderUri] to [parentUri]. */
    suspend fun moveOut(context: Context, documentUri: Uri, trashFolderUri: Uri, parentUri: Uri): MoveResult =
        throw NotImplementedError("#539 part A: TrashFolder.moveOut")
}
