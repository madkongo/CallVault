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
import com.baba.callvault.data.userdata.UserDataStore
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend

/**
 * Carries a recording's transcript, summary, speaker turns, note, shape, tags, star and marks over to its new name when
 * the file was renamed outside the app (C100). Never deletes anything.
 */
object TranscriptRekey {

    private const val TAG = "CV:TranscriptRekey"

    /**
     * True when everything held under [from] now lives under [to] (or nothing was held). False, with nothing changed,
     * when [to] already has data of its own or the move failed; the caller then leaves the old row alone.
     */
    suspend fun rename(context: Context, from: String, to: String): Boolean {
        if (from == to) return true
        // Before the first transcription there is no database, and creating one just to find it empty is wasteful.
        if (!TranscriptDatabase.exists(context)) return true
        return runCatchingSuspend { TranscriptDatabase.get(context).rekeyDao().rekey(from, to) }
            .onFailure { AppLogger.w(TAG, "Could not move the data of a renamed recording: ${it.message}") }
            .getOrDefault(false)
            .also { moved ->
                if (moved) {
                    // What else is keyed by the name: the transcribe-again backup, and the sidecar ledger.
                    TranscribeAgainBackup.rename(context, from, to)
                    UserDataStore.onRenamed(context, from, to)
                }
                if (!moved) {
                    AppLogger.w(TAG, "The data of a renamed recording was not moved; kept under its old name")
                    com.baba.callvault.system.storage.DriveCopyJournal.record(context, "rename re-link: the data of a renamed recording was not moved; kept under its old name")
                }
            }
    }

    /** Whether the transcript database holds anything at all under [name]. False when it cannot be read. */
    suspend fun hasData(context: Context, name: String): Boolean {
        if (!TranscriptDatabase.exists(context)) return false
        return runCatchingSuspend { TranscriptDatabase.get(context).rekeyDao().userRowsFor(name) > 0 }.getOrDefault(false)
    }
}
