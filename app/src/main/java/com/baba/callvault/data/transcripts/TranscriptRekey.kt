/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import android.content.Context
import androidx.room.withTransaction
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.userdata.UserDataStore
import com.baba.callvault.services.playback.PlaybackLevels
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/**
 * Carries a recording's transcript, summary, speaker turns, note, shape, tags, star and marks over to its new name when
 * the file was renamed outside the app (C100), and its text-delete stamps and sidecar mark (G11-A2). Never deletes user data.
 */
object TranscriptRekey {

    private const val TAG = "CV:TranscriptRekey"

    /**
     * True when everything held under [from] now lives under [to] (or nothing was held). False, with nothing changed,
     * when [to] already has data of its own or the move failed; the caller then leaves the old row alone.
     */
    suspend fun rename(context: Context, from: String, to: String): Boolean {
        if (from == to) return true
        // Before the first transcription there is no database, and creating one just to find it empty is wasteful. The playback
        // volume (#689) is kept outside it, so it still follows the rename.
        if (!TranscriptDatabase.exists(context)) {
            moveLevel(context, from, to)
            copyMark(from, to)
            return true
        }
        // The data move and the ledger move are ONE transaction: a ledger that failed to follow rolls the rename back.
        return runCatchingSuspend {
            val db = TranscriptDatabase.get(context)
            db.withTransaction {
                val moved = db.rekeyDao().rekey(from, to)
                if (moved) UserDataStore.renameLedgerIn(db, from, to)
                // The text-delete marks follow, in the same transaction (G11-A2 §2.3, R3-M2): a clash keeps the earlier dirty
                // mark and the higher stamp id, so a rename never fails on them, and a forwarded run still meets its stamp.
                if (moved) db.textDeleteDao().rekeyMarks(from, to)
                moved
            }
        }
            .onFailure { AppLogger.w(TAG, "Could not move the data of a renamed recording: ${it.message}") }
            .getOrDefault(false)
            .also { moved ->
                if (moved) {
                    // What else is keyed by the name: the transcribe-again backup, and the sidecar write for the new name.
                    TranscribeAgainBackup.rename(context, from, to)
                    moveLevel(context, from, to)
                    copyMark(from, to)
                    // The old name's count of failed summary stores goes with it; the new name starts clean.
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.baba.callvault.summary.SummaryStoreFailures.clear(context, listOf(from, to))
                    }
                    UserDataStore.requestWrite(context)
                }
                if (!moved) {
                    AppLogger.w(TAG, "The data of a renamed recording was not moved; kept under its old name")
                    com.baba.callvault.system.storage.DriveCopyJournal.record(context, SafeLine.of(LibraryLines.RENAME_RELINK_DATA_NOT_MOVED))
                }
            }
    }

    /** The app-call mark follows a rename that succeeded (#560 D13; review L3: a refused rename marks nothing). Never fails. */
    private suspend fun copyMark(from: String, to: String) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.baba.callvault.data.recordings.AppCallNames.copy(from, to) }
    }

    /** The recording's playback volume follows its data; never fails the rename (a lost level is one slider move). */
    private suspend fun moveLevel(context: Context, from: String, to: String) {
        runCatchingSuspend { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { PlaybackLevels.rename(context, from, to) } }
            .onFailure { AppLogger.w(TAG, "Could not move a renamed recording's playback level: ${it.javaClass.simpleName}") }
    }

    /** Whether the transcript database holds anything at all under [name]. False when it cannot be read. */
    suspend fun hasData(context: Context, name: String): Boolean {
        if (!TranscriptDatabase.exists(context)) return false
        return runCatchingSuspend { TranscriptDatabase.get(context).rekeyDao().userRowsFor(name) > 0 }.getOrDefault(false)
    }
}
