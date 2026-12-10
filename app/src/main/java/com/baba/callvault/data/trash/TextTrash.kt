/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import com.baba.callvault.data.transcripts.db.TranscriptDatabase

/**
 * PART D owns this file. The text trash (T1-T4): a transcript or summary delete writes its rows into `trash_text` and a TRANSCRIPT
 * or SUMMARY [com.baba.callvault.data.transcripts.db.TrashEntry] in the deleter's OWN transaction, before the rows go.
 */
object TextTrash {

    /**
     * Inside LibraryTextDeleter's transaction, BEFORE the rows are deleted: the payload of [displayName]'s [page] text (Transcripts:
     * the transcript row and its segments; Summaries: the summary row) into `trash_text`, and its entry (state IN_TRASH,
     * hidesName = false, keepDays = [keepDays]). Throws to roll the whole delete back.
     */
    suspend fun writeInTransaction(
        db: TranscriptDatabase,
        displayName: String,
        page: com.baba.callvault.data.transcripts.LibraryRowActions.Page,
        now: Long,
        keepDays: Int,
    ): Unit = throw NotImplementedError("#539 part D: TextTrash.writeInTransaction")

    /**
     * Puts [key]'s text back in one transaction: re-inserts the rows, clears the #475 user-deleted mark (TRANSCRIPT), drops the
     * entry and its payload, and re-dirties the `.md`. [RestoreResult.NewerText] when a newer row exists (F15), nothing changed.
     * Called by part A's [RecordingTrash.restore] for text keys.
     */
    suspend fun restore(context: Context, key: TrashKey): RestoreResult =
        throw NotImplementedError("#539 part D: TextTrash.restore")

    /** Deletes [key]'s payload and entry for good. Called by part A's empty for text keys. */
    suspend fun deleteForever(context: Context, key: TrashKey): Boolean =
        throw NotImplementedError("#539 part D: TextTrash.deleteForever")
}
