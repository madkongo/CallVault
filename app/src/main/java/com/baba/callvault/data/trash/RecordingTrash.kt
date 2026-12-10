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
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashTotals
import kotlinx.coroutines.flow.Flow

/**
 * The trash bin (BabApps #539, design §1). SHARED CONTRACT, frozen by Phase 0 (docs/dev-notes/2026-12-10-trash-contracts.md).
 *
 * Every act runs inside [com.baba.callvault.data.recordings.RecordingDeleter.withDeleteLock], so a trash, a restore, an empty and
 * a delete never interleave (F18). Every act writes its journal state BEFORE it touches a document (F1, F2). Unknown means keep:
 * a provider that does not answer changes nothing and the entry stays as it is.
 *
 * The real implementation is [RecordingTrashImpl] (part A); [get] is the one way production code obtains it.
 */
interface RecordingTrash {

    /**
     * U1, U2, U3, U8: every copy of each item's name, in every configured folder, into the trash (phone copy moved, or marked in
     * place; Drive copy marked), then the catalog row dropped with no cascade. [stillWanted] is asked inside the lock right before
     * anything is touched, exactly as [com.baba.callvault.data.recordings.RecordingDeleter.deleteRecordings] does.
     */
    suspend fun trash(items: List<RecordingItem>, stillWanted: (() -> Boolean)? = null): TrashOutcome

    /**
     * U9 (the after-call timeout): ONLY the documents at [uris] of [displayName], never by name. [hidesName] is false when another
     * copy of the call stays in the library (the timeout may not touch it): the entry then takes the copies without hiding the call.
     */
    suspend fun trashCopies(displayName: String, uris: List<Uri>, hidesName: Boolean, stillWanted: (() -> Boolean)?): TrashOutcome

    /** Puts entries back (recordings: files moved back, catalog row re-created, un-hidden; text: part D's [TextTrash.restore]). */
    suspend fun restore(keys: List<TrashKey>): RestoreOutcome

    /** "Delete permanently" on trash rows: the user's own tap, never frozen. Empties exactly as the design's §1.5 "Empty" steps. */
    suspend fun deleteForever(keys: List<TrashKey>): EmptyOutcome

    /** "Empty trash": [deleteForever] of every IN_TRASH entry. */
    suspend fun emptyAll(): EmptyOutcome

    /** The timed empty: entries due at or before [now]. Held by the distribution freeze (FrozenConsumer.TRASH_EMPTY, F16). */
    suspend fun emptyExpired(now: Long): EmptyOutcome

    /**
     * F13: empties the OLDEST trashed phone copies, one entry at a time, until [needBytes] more are free above the recorder's
     * low-space line, only when a recording would otherwise fail. Logs always-on (counts only) and posts the one notification.
     */
    suspend fun freeSpaceForRecording(needBytes: Long): FreeSpaceOutcome

    /** App start and the worker: finishes every entry left MOVING, RESTORING or EMPTYING by a dead process (F1, F2). Returns how many. */
    suspend fun drain(): Int

    /** Entries the screen lists, newest first (storage; real in Phase 0). */
    fun observeEntries(): Flow<List<TrashEntry>>

    fun observeTotals(): Flow<TrashTotals>

    /** F17: the IN_TRASH entries a keep time of [newKeepDays] would make due at [now] (the "N calls will be deleted now" confirm). */
    suspend fun dueIfKeepDays(newKeepDays: Int, now: Long): List<TrashEntry>

    companion object {
        /** The production instance. [context] is reduced to the application context. */
        fun get(context: Context): RecordingTrash {
            val app = context.applicationContext
            return RecordingTrashImpl(app, RoomTrashStore(TranscriptDatabase.get(app)), PreferencesTrashSettings(app))
        }
    }
}
