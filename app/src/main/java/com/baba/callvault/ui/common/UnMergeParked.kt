/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import com.baba.callvault.R
import com.baba.callvault.data.merge.UnMergeRun
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.DocState
import com.baba.callvault.system.storage.DocumentProbe
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The un-merges the automatic resume gave up on (BabApps #582, round 4): what the notice and the Home card say, from the state the
 * journal and the catalogue are really in, so the words match it.
 *
 * Parked means: a journal exists, the resume made no further attempt at its last look, and no attempt has begun since. The Home card
 * shows while one exists, whatever the state of the notification.
 */
internal object UnMergeParked {

    /** What is left of the merged call, which decides the words. */
    enum class State(@StringRes val words: Int) {
        /** The joined recording is still there (or on Drive only): the restored calls and it are kept. */
        JOINED_KEPT(R.string.unmerge_resume_stuck),

        /** The joined call's own entry was removed by an earlier run: only the clean-up is left. */
        ROW_GONE(R.string.unmerge_resume_stuck_cleanup),

        /** An earlier attempt removed the joined recording's file but its entry stayed. */
        FILE_GONE(R.string.unmerge_resume_stuck_file_gone),
    }

    /** One parked un-merge: [label] is what the list calls the recording, never the file name when a better one exists. */
    data class Item(val mergedName: String, val label: String, val state: State)

    /** The state of [mergedName]'s un-merge, or null when there is nothing left to finish (the journal is then stale). */
    suspend fun stateOf(context: Context, mergedName: String): State? {
        val db = RecordingDatabase.get(context)
        if (db.mergePartDao().partsOf(mergedName).isEmpty()) return null
        val row = db.recordingDao().findByName(mergedName) ?: return State.ROW_GONE
        val local = row.localUri ?: return State.JOINED_KEPT
        return if (DocumentProbe.stateOf(context, Uri.parse(local)) == DocState.MISSING) State.FILE_GONE else State.JOINED_KEPT
    }

    /** The words for [item], in the app's language. */
    fun text(context: Context, item: Item): String = LocalizedContext.of(context).getString(item.state.words, item.label)

    /**
     * Every parked un-merge. A journal whose merged call is gone (deleted since) is dropped here and its notice withdrawn: there is
     * nothing to finish, and a card for it would be false. Never throws.
     */
    suspend fun list(context: Context): List<Item> = withContext(Dispatchers.IO) {
        runCatchingSuspend {
            UnMergeRun.parkedNames(context.filesDir).mapNotNull { name ->
                val state = stateOf(context, name)
                if (state == null) {
                    settleStale(context, name)
                    null
                } else {
                    Item(name, RecordingsRepository.labelFor(context, name), state)
                }
            }
        }.getOrElse {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(CARD_STEP), Arg.cls(it)))
            emptyList()
        }
    }

    /** A journal with nothing left to finish: dropped, its notice withdrawn, one always-on line. */
    fun settleStale(context: Context, mergedName: String) {
        CallEndLog.record(context, SafeLine.of(UnMergeLines.JOURNAL_DROPPED))
        if (!UnMergeRun.dropJournal(context.filesDir, mergedName)) CallEndLog.record(context, SafeLine.of(UnMergeLines.JOURNAL_NOT_CLEARED))
        UnMergeStuckNotice.cancel(context, mergedName, UnMergeStuckNotice.Why.GONE)
    }

    private const val CARD_STEP = 7
}
