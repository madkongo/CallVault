/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.DocState
import com.baba.callvault.system.storage.DocumentProbe
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines

/** Takes a call's files and row out of the library once a merge or an un-merge holds its audio elsewhere (moved out of [MergeService]). */
object MergeRetire {

    /** What [deleteInputFiles] did. */
    sealed interface Retire {
        /** Every copy is gone; [entry] is the row as it was read right before (fresh, BabApps #582 D7). */
        data class Deleted(val entry: RecordingEntry) : Retire

        /** The input has no row any more (an earlier run retired it, or it was removed): nothing was deleted (D7). */
        data object AlreadyGone : Retire

        /** The folder refused a copy: it stays where it is, and so does its row. */
        data object Kept : Retire
    }

    /**
     * Deletes a merged input's audio (owner decision N2, option A): only the audio, because its .md and .json stay beside it, like the rest
     * of its kept data (the .json is written only when a call is recorded and could never be made again for un-merge). They go when the last
     * merged call holding this part is deleted for good (see HiddenMergeParts).
     *
     * The row is read by [name], right here (BabApps #582 D7): never from a snapshot taken before the join. With no row nothing is deleted
     * (`MERGE_INPUT_ALREADY_GONE`): the old fallback to the snapshot was the path that deleted a call trashed in place, and its Drive copy.
     */
    suspend fun deleteInputFiles(context: Context, name: String): Retire {
        val entry = RecordingDatabase.get(context).recordingDao().findByName(name) ?: run {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.MERGE_INPUT_ALREADY_GONE))
            return Retire.AlreadyGone
        }
        val kept = deleteFiles(context, entry).orEmpty()
        if (kept.isEmpty()) return Retire.Deleted(entry)
        kept.forEach { CallEndLog.record(context, SafeLine.of(UnMergeLines.MERGE_INPUT_KEPT, Arg.code(it))) }
        return Retire.Kept
    }

    /**
     * Deletes [entry]'s device copy and then its Drive copy; the kinds the folder refused, or null when [holdOff] said stop before a copy.
     * A copy that is already gone (an earlier run removed it) is neither deleted nor reported as refused.
     */
    fun deleteFiles(context: Context, entry: RecordingEntry, holdOff: () -> Boolean = { false }): List<RecordingDeleter.CopyKind>? {
        val kept = ArrayList<RecordingDeleter.CopyKind>()
        val copies = listOfNotNull(entry.localUri?.let { RecordingDeleter.CopyKind.DEVICE to it }, entry.driveUri?.let { RecordingDeleter.CopyKind.DRIVE to it })
        copies.forEachIndexed { n, (kind, raw) ->
            if (n > 0 && holdOff()) return null
            val uri = Uri.parse(raw)
            if (DocumentProbe.stateOf(context, uri) == DocState.MISSING) return@forEachIndexed
            if (!SafHelper.deleteDocument(DocumentFile.fromSingleUri(context, uri), entry.displayName)) kept += kind
        }
        return kept
    }
}
