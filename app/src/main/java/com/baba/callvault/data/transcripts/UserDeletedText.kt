/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.data.transcripts

import android.content.Context
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.diagnostics.CallEndLog

/**
 * The lasting "the user deleted this transcript" mark (BabApps #475; table `user_deleted_text`).
 *
 * | who | what |
 * |---|---|
 * | [LibraryTextDeleter], a Transcripts-page delete | sets it, in the delete's own transaction |
 * | the queue's pick ([com.baba.callvault.transcription.TranscriptionQueue.pending]) and the pre-check of every run that is not a tap ([com.baba.callvault.transcription.RunPreCheck]) | skip a marked recording, with an always-on line |
 * | the user's own Transcribe or Transcribe again ([TranscriptRepository.retry], [TranscribeAgain.start]) | clears it ([clearOnUserRequest]) |
 * | a rename ([TranscriptRekey]) and a merge ([com.baba.callvault.data.merge.MergeMetadata]) | carry it, the later time wins |
 *
 * Never pruned: the 7-day stamp prune does not reach it.
 */
object UserDeletedText {

    /** Clears the mark for a user's own request. Never creates the database; a failure is logged and the tap goes on. */
    suspend fun clearOnUserRequest(context: Context, displayName: String) {
        if (!TranscriptDatabase.exists(context)) return
        try {
            TranscriptDatabase.get(context).textDeleteDao().clearUserDeleted(displayName)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            // The tap itself still runs (a tap is never blocked by the mark); only automatic runs keep skipping it.
            val failureClass = e.javaClass.simpleName
            CallEndLog.record(context, "transcription request: deleted-by-user mark not cleared ($failureClass); automatic runs keep skipping it")
        }
    }
}
