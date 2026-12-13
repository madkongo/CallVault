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
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend

/** The catalogue side of an un-merge (moved out of [MergeService]): which parts are still here, and writing or taking back the parts' rows. */
internal object UnMergeRows {

    private const val TAG = "CV:Merge"

    /**
     * True when [part]'s original is still catalogued on the phone, opens, and has exactly the frames the merge
     * took from it, so un-merge can leave it be. Any failure to prove that returns false (the part is restored).
     */
    suspend fun originalStillMatches(context: Context, part: MergePartEntry): Boolean {
        val row = runCatchingSuspend { RecordingDatabase.get(context).recordingDao().findByName(part.partName) }.getOrNull()
        val uri = row?.localUri?.let(Uri::parse) ?: return false
        val frames = runCatchingSuspend {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { MergeFormat.frameCount(it.fileDescriptor) }
        }.getOrNull()
        return frames != null && frames == part.frameCount
    }

    /**
     * The origin a restored part comes back with (BabApps #582, design §10 item 4): its own, as the merge recorded it, so a foreign call is
     * never restored as CallVault's own. A manifest written before schema v10 has none: LEGACY, the origin of rows that predate origins.
     */
    fun restoredOrigin(part: MergePartEntry): com.baba.callvault.data.recordings.db.RecordingOrigin =
        part.originalOrigin?.let { com.baba.callvault.data.recordings.db.RecordingOrigin.fromStored(it) } ?: com.baba.callvault.data.recordings.db.RecordingOrigin.LEGACY

    /** Why [catalogueParts] stopped, and whether it managed to put every row it had changed back. */
    data class RowFailure(val part: String, val reason: String, val rowsUndone: Boolean)

    /**
     * Writes each part's catalog row for its [published] copy. On the first failure, puts back every row it had
     * changed (a part catalogued before keeps its earlier row; a hidden part loses only its new row, never its kept
     * data) and returns why; null when every row was written.
     */
    suspend fun catalogueParts(
        context: Context,
        parts: List<MergePartEntry>,
        published: List<Uri>,
    ): RowFailure? {
        val dao = RecordingDatabase.get(context).recordingDao()
        val before = mutableListOf<Pair<String, RecordingEntry?>>()
        for ((i, part) in parts.withIndex()) {
            val previous = runCatchingSuspend { dao.findByName(part.partName) }.getOrElse { e ->
                return RowFailure(part.partName, e.message ?: e.javaClass.simpleName, undoRows(context, before))
            }
            before += part.partName to previous
            val uri = published[i]
            val failure = RecordingCatalog.recordLocalReporting(context, part.partName, uri, SafHelper.fileSize(context, uri), part.originalLastModified, restoredOrigin(part))
            if (failure != null) {
                return RowFailure(part.partName, failure.message ?: failure.javaClass.simpleName, undoRows(context, before))
            }
        }
        return null
    }

    /**
     * Puts the rows [catalogueParts] changed back as they were, without touching any part's kept data. True when
     * every one was put back.
     */
    internal suspend fun undoRows(
        context: Context,
        before: List<Pair<String, RecordingEntry?>>,
        dao: com.baba.callvault.data.recordings.db.RecordingDao = RecordingDatabase.get(context).recordingDao(),
    ): Boolean {
        var failed = 0
        before.forEach { (name, previous) ->
            runCatchingSuspend {
                if (previous != null) dao.upsert(previous)
                else dao.deleteByName(name) // forgetName's own write, but one that reports a failure
            }.onFailure {
                failed++
                AppLogger.e(TAG, "Could not undo the row for $name after a failed un-merge: ${it.message}")
            }
        }
        // Always-on, counts only: a row left behind is a part that looks catalogued when the un-merge was undone.
        if (failed > 0) CallEndLog.record(context, SafeLine.of(UnMergeLines.ROWS_NOT_UNDONE, Arg.count(failed)))
        return failed == 0
    }
}
