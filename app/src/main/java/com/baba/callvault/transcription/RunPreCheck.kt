/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.data.transcripts.TranscribeAgainBackup
import com.baba.callvault.data.transcripts.db.TranscriptDao
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/**
 * G10 §2.2 step 1b (r2 M5): one read of the transcript database before any `mark(RUNNING)`, model load or decode.
 *
 * | read | answer |
 * |---|---|
 * | the request carries the explicit UNREAD flag | [Blocked]: not run, the row settled, "tap again" |
 * | an automatic run (not a tap) of a transcript the user deleted (#475, the lasting mark) | [Blocked]: not run, the row settled |
 * | newest `(name, TRANSCRIPT)` stamp `id > requestSeq` | [Blocked]: not run, the row settled |
 * | the read throws | [StoreUnread]: not run, row QUEUED with its reason, retried |
 * | no transcript database | [Proceed] with no current row (nothing can have been deleted) |
 * | READ, no newer stamp | [Proceed] with the current row |
 */
object RunPreCheck {

    sealed interface Result
    data class Proceed(val current: TranscriptEntry?) : Result
    data class Blocked(val template: LibraryLines, val tellUser: Boolean) : Result
    /** [rowExists] is whether a row is known to exist: only then is it marked QUEUED, so no row is ever created for a name. */
    data class StoreUnread(val rowExists: Boolean) : Result

    const val STORE_UNREAD_REASON = "could not read the transcript store"

    suspend fun check(context: Context, token: RunToken, dao: () -> TranscriptDao): Result {
        // A tap is told (it can be tapped again); a sweep's own unreadable pick retries silently (r2 L1g).
        if (token.requestSeqUnread && token.kind != RunKind.SWEEP) return Blocked(LibraryLines.RUN_NOT_RUN_UNCONFIRMED, tellUser = true)
        if (!TranscriptDatabase.exists(context)) return Proceed(null)
        val current = try {
            dao().findTranscript(token.name)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (_: Exception) {
            return StoreUnread(rowExists = false)
        }
        if (token.requestSeqUnread) return StoreUnread(rowExists = current != null)
        // #475: an automatic run (sweep, queue drain, after-call) never brings back a transcript the user deleted; only a tap may.
        if (token.kind != RunKind.TAP) {
            val deleted = try {
                TranscriptDatabase.get(context).textDeleteDao().userDeleted(token.name)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (_: Exception) {
                return StoreUnread(rowExists = current != null)
            }
            if (deleted != null) {
                CallEndLog.record(context, SafeLine.of(LibraryLines.RUN_NOT_RUN_USER_DELETED))
                return Blocked(LibraryLines.RUN_NOT_RUN_USER_DELETED, tellUser = false)
            }
        }
        return when (val stamp = DeleteStamps.newestId(context, token.name, DeleteStamps.Kind.TRANSCRIPT)) {
            is DeleteStamps.Read -> if (stamp.id > token.requestSeq) Blocked(LibraryLines.RUN_NOT_RUN_DELETED_AFTER_REQUEST, tellUser = false) else Proceed(current)
            DeleteStamps.None -> Proceed(current)
            DeleteStamps.Unread -> StoreUnread(rowExists = current != null)
        }
    }

    /**
     * Settles a blocked run's row, so it is never left spinning and never re-created for a deleted name (§2.2 step 1b):
     * - no row (the user deleted it): nothing is written;
     * - a redo (words plus a kept-aside row): the finished row is restored;
     * - a wordless QUEUED/RUNNING row: deleted only when no other unfinished request and no other live run exists for the
     *   name; an unreadable answer leaves it for `releaseStaleWork` (r3 L2).
     */
    suspend fun settle(
        context: Context,
        dao: TranscriptDao,
        token: RunToken,
        otherRequestExists: suspend () -> Boolean?,
    ) {
        val name = token.name
        val row = dao.findTranscript(name) ?: return
        if (row.state != TranscriptState.QUEUED && row.state != TranscriptState.RUNNING) return
        val hasWords = dao.segmentsFor(name).isNotEmpty()
        if (hasWords && TranscribeAgainBackup.peek(context, name) != null) {
            TranscribeAgainBackup.restore(context, dao, name)
            return
        }
        if (hasWords) return
        val liveOther = EngineRuns.snapshot().any { it !== token && it.name == name && it.kind in RunKind.TRANSCRIPTION }
        if (liveOther) return
        if (otherRequestExists() == false) dao.deleteFor(name)
    }
}
