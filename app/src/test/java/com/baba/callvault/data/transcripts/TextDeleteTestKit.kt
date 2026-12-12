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
import com.baba.callvault.system.interop.TextSidecarRefresh
import com.baba.callvault.transcription.DeleteStamps

/**
 * The full reset for the G11-A2 tests (FIXER-RULES test isolation): the two text-delete tables emptied, and every static these
 * tests change put back, so no class leaks into the next one in the same JVM.
 */
internal object TextDeleteTestKit {

    private val defaultCancels = LibraryTextDeleter.cancels
    private val defaultEnqueue = LibraryTextDeleter.enqueueWorker
    private val defaultClock = LibraryTextDeleter.clock

    fun clearTables(context: Context) {
        if (!TranscriptDatabase.exists(context)) return
        val sql = TranscriptDatabase.get(context).openHelper.writableDatabase
        sql.execSQL("DELETE FROM text_delete_stamps")
        sql.execSQL("DELETE FROM sidecar_dirty")
        sql.execSQL("DELETE FROM user_deleted_text")
    }

    fun reset(context: Context) {
        clearTables(context)
        LibraryTextDeleter.cancels = defaultCancels
        LibraryTextDeleter.enqueueWorker = defaultEnqueue
        LibraryTextDeleter.insideTransactionForTest = null
        LibraryTextDeleter.clock = defaultClock
        LibraryTextDeleter.resetForTest()
        TextSidecarRefresh.resetForTest()
        DeleteStamps.reader = null
    }
}
