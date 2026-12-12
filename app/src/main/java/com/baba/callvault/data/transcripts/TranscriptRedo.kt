/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import android.content.Context
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The "Transcribe again" runs still open (G10 §7.2, N2-134): a QUEUED or RUNNING row whose finished transcript is kept aside in
 * [TranscribeAgainBackup]. Its old words are still there, so the Transcripts page lists it as readable too, and its Delete
 * says that the new run is cancelled. Kept apart from [LibraryCounts], whose counts never open the database to look.
 */
object TranscriptRedo {

    /**
     * The working [entries] with a redo open. Null when the backup cannot be read: the page then shows them in working only
     * (unknown never shows a row as readable). One small preferences file, read on IO.
     */
    suspend fun names(context: Context, entries: List<TranscriptEntry>): Set<String>? = withContext(Dispatchers.IO) {
        runCatchingSuspend {
            entries.filter { TranscriptsPage.isWorking(it) && TranscribeAgainBackup.peek(context, it.displayName) != null }
                .mapTo(HashSet()) { it.displayName }
        }.getOrNull()
    }

    /**
     * Whether [displayName]'s transcript is a redo that is queued or running (the Delete dialog's "The new transcription is
     * cancelled"). Null when the backup or the row cannot be read: the dialog then adds nothing.
     */
    suspend fun isOpen(context: Context, displayName: String): Boolean? = withContext(Dispatchers.IO) {
        runCatchingSuspend {
            // The backup first: an unreadable one is unknown whatever the row says. No database means no row to redo.
            val kept = TranscribeAgainBackup.peek(context, displayName) != null
            val row = if (kept && TranscriptDatabase.exists(context)) TranscriptDatabase.get(context).transcriptDao().findTranscript(displayName) else null
            row != null && TranscriptsPage.isWorking(row)
        }.getOrNull()
    }
}
