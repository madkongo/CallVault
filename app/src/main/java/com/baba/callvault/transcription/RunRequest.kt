/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import java.util.UUID

/**
 * Who asked for a transcription, as the runner turns it into one [RunToken] per recording (G10 §2.0, §2.7).
 *
 * @param requestSeq the delete-stamp sequence read when a NAMED run was requested; absent is 0, never "unreadable"
 *   (r3 R3-2). Null for the sweep, which is itself the request of each recording it reaches, so it reads the sequence
 *   then (§2.7). Before G11-A2 nothing is read at the request sites and `DeleteStamps` answers None, so this is 0.
 * @param requestSeqUnread the explicit UNREAD flag a request site sets when it could not read the sequence (r2 M5).
 */
data class RunRequest(
    val kind: RunKind = RunKind.SWEEP,
    val workId: UUID? = null,
    val requestSeq: Long? = null,
    val requestSeqUnread: Boolean = false,
) {
    suspend fun tokenFor(context: Context, name: String, engine: RunEngine): RunToken {
        val (seq, unread) = if (requestSeq != null || requestSeqUnread) (requestSeq ?: 0L) to requestSeqUnread
        else when (val read = DeleteStamps.maxId(context)) {
            is DeleteStamps.Read -> read.id to false
            DeleteStamps.None -> 0L to false
            DeleteStamps.Unread -> 0L to true
        }
        return RunToken(kind, name, engine, workId, requestSeq = seq, requestSeqUnread = unread)
    }
}
