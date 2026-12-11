/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import androidx.room.withTransaction
import androidx.work.ExistingWorkPolicy
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.userdata.UserDataStore
import com.baba.callvault.system.interop.TextSidecarRefresh
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrashFileLines

/**
 * PART A, contracts note 7: while a name was hidden by the trash, the backfill dropped its dirty ledger rows. Whatever puts a call
 * back in the library (a restore, the Drive give-back of an empty) calls this AFTER its entry is gone, so the sidecars catch up.
 */
internal object TrashRedirty {
    suspend fun run(context: Context, name: String, now: Long) {
        val log = TrashLog(context)
        runCatchingSuspend {
            val db = TranscriptDatabase.get(context)
            db.withTransaction {
                db.userSyncDao().ensureDirty(name, now)
                db.textDeleteDao().markDirty(name, now)
            }
        }.onFailure { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return }
        UserDataStore.requestWrite(context)
        runCatchingSuspend { TextSidecarRefresh.enqueue(context, ExistingWorkPolicy.APPEND_OR_REPLACE) }
            .onFailure { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))) }
    }
}
