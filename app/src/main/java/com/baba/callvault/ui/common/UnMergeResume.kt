/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import com.baba.callvault.data.merge.MergeFailure
import com.baba.callvault.data.merge.MergeMetadata
import com.baba.callvault.data.merge.MergeService
import com.baba.callvault.data.merge.UnMergeRun
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import kotlin.coroutines.cancellation.CancellationException

/**
 * At app start: finishes an un-merge a dead process left half-way (BabApps #582, review round 2).
 *
 * A journal exists only after an un-merge published its first part, so its presence means the run did not end. What is left depends on
 * where it died:
 *  - the merged call still has its manifest: restored parts may sit beside it, so the un-merge is run again ([MergeService.unMerge] reuses
 *    what is published and catalogued, and the merged call goes last). It is finished automatically rather than offered, because the person
 *    already asked for exactly this and confirmed it, the re-run is idempotent (a part is reused only when its bytes match), and a question
 *    about half-finished bookkeeping is one nobody can answer. The result is told with [UnMergeUnseen], in the dialog's own words.
 *  - the merged call and its manifest are gone: the calls are back and only the merged call's own leftover data may remain; it is cleared,
 *    quietly (nothing for the person to decide or do).
 *  - the merged call is there but its manifest is not: nothing to finish; the record is dropped.
 * Every branch writes an always-on line, and a failure keeps the journal so the next start tries again (at most once per process start).
 */
object UnMergeResume {

    suspend fun run(context: Context) {
        try {
            for (name in UnMergeRun.pendingNames(context.filesDir)) finish(context, name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(0), Arg.cls(e)))
        }
    }

    private suspend fun finish(context: Context, name: String) {
        val db = RecordingDatabase.get(context)
        val hasManifest = db.mergePartDao().partsOf(name).isNotEmpty()
        val hasRow = db.recordingDao().findByName(name) != null
        if (hasManifest) {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.RESUMING))
            val failure = when (val outcome = MergeService.unMerge(context, name)) {
                is MergeService.Outcome.Refused -> outcome.failure
                is MergeService.Outcome.Failed -> outcome.failure
                else -> null
            }
            // A person's own un-merge of the same call is running: it will tell its own result.
            if (failure != MergeFailure.UNMERGE_RUNNING) UnMergeUnseen.tell(context, failure)
            return
        }
        if (!hasRow) {
            try {
                MergeMetadata.onUnMerge(context, name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(RETIRE_STEP), Arg.cls(e)))
                return // the journal stays: the next start tries again
            }
        }
        CallEndLog.record(context, SafeLine.of(UnMergeLines.JOURNAL_DROPPED))
        if (!UnMergeRun.dropJournal(context.filesDir, name)) CallEndLog.record(context, SafeLine.of(UnMergeLines.JOURNAL_NOT_CLEARED))
    }

    private const val RETIRE_STEP = 5
}
