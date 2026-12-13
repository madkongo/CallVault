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
import com.baba.callvault.data.merge.CallBusy
import com.baba.callvault.data.merge.MergeGuard
import com.baba.callvault.data.merge.RunClaim
import com.baba.callvault.data.merge.RunJournal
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

    /** Which row the Home card shows for one journal no live run holds (D12, D16). */
    enum class Row { PENDING, WAITING_CALL, PARKED, DAMAGED, UNREADABLE }

    /**
     * One card row. [key] is the merged name (un-merge), the output name (merge), or the quarantined file's name (DAMAGED); [label] is what
     * the list calls the recording. [state] is set for a parked un-merge (its round-4 words).
     */
    data class Item(
        val mergedName: String,
        val label: String,
        val state: State?,
        val kind: RunJournal.Kind = RunJournal.Kind.UNMERGE,
        val row: Row = Row.PARKED,
    )

    /** The state of [mergedName]'s un-merge, or null when there is nothing left to finish (the journal is then stale). */
    suspend fun stateOf(context: Context, mergedName: String): State? {
        val db = RecordingDatabase.get(context)
        if (db.mergePartDao().partsOf(mergedName).isEmpty()) return null
        val row = db.recordingDao().findByName(mergedName) ?: return State.ROW_GONE
        val local = row.localUri ?: return State.JOINED_KEPT
        return if (DocumentProbe.stateOf(context, Uri.parse(local)) == DocState.MISSING) State.FILE_GONE else State.JOINED_KEPT
    }

    /** The words for [item], in the app's language. */
    fun text(context: Context, item: Item): String {
        val c = LocalizedContext.of(context)
        val merge = item.kind == RunJournal.Kind.MERGE
        return when (item.row) {
            Row.UNREADABLE -> c.getString(R.string.run_card_unreadable)
            Row.DAMAGED -> c.getString(R.string.run_card_damaged)
            Row.PENDING -> c.getString(if (merge) R.string.run_card_merge_pending else R.string.run_card_unmerge_pending, item.label)
            Row.WAITING_CALL -> c.getString(if (merge) R.string.run_card_merge_waiting_call else R.string.run_card_unmerge_waiting_call, item.label)
            Row.PARKED -> if (merge || item.state == null) c.getString(R.string.run_card_merge_parked, item.label) else c.getString(item.state.words, item.label)
        }
    }

    /**
     * Every journal no live run in this process holds (D12): pending, waiting for a call, parked, damaged; and the UNREADABLE row when the
     * journals could not be read for 10 minutes. A journal a live run holds is never listed and never dropped here (general L-list).
     * Never throws.
     */
    suspend fun list(context: Context): List<Item> = withContext(Dispatchers.IO) {
        runCatchingSuspend {
            val views = MergeGuard.views(context)
            if (views == null) return@runCatchingSuspend if (MergeGuard.unreadable.value) listOf(Item("", "", null, row = Row.UNREADABLE)) else emptyList()
            val live = CallBusy.liveJournalFiles()
            val items = ArrayList<Item>()
            for ((fileName, view) in views) {
                if (fileName in live) continue
                if (view.damaged) {
                    items += Item(fileName, "", null, row = Row.DAMAGED)
                    continue
                }
                val (kind, j) = RunJournal.all(context.filesDir).firstOrNull { RunJournal.fileNameOf(it.second.kind, it.second.key) == fileName }
                    ?.let { it.second.kind to it.second } ?: continue
                val row = when {
                    j.parked -> Row.PARKED
                    j.waits > 0 -> Row.WAITING_CALL
                    else -> Row.PENDING
                }
                val state = if (kind == RunJournal.Kind.UNMERGE && row == Row.PARKED) stateOf(context, j.key) ?: State.ROW_GONE else null
                items += Item(j.key, RecordingsRepository.labelFor(context, j.key), state, kind, row)
            }
            items.forEach { CardShown.once(context, it) }
            items
        }.getOrElse {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(CARD_STEP), Arg.cls(it)))
            emptyList()
        }
    }

    /** `CARD_SHOWN(kind, row)` once per process per journal. */
    private object CardShown {
        private val told = java.util.Collections.synchronizedSet(HashSet<String>())
        fun once(context: Context, item: Item) {
            if (told.add(item.kind.name + item.mergedName)) CallEndLog.record(context, SafeLine.of(UnMergeLines.CARD_SHOWN, Arg.code(item.kind), Arg.code(item.row)))
        }
    }

    /**
     * An un-merge journal with nothing left to finish: dropped under a takeover claim only (D12), so a journal a live run holds is never
     * dropped; its notice withdrawn; one always-on line.
     */
    suspend fun settleUnderTakeover(context: Context, mergedName: String) {
        val held = (RunClaim.take(context, RunClaim.Request.Takeover(RunJournal.Kind.UNMERGE, mergedName)) as? RunClaim.Taken.Ok)?.held ?: return
        CallEndLog.record(context, SafeLine.of(UnMergeLines.JOURNAL_DROPPED))
        if (!RunClaim.release(context, held, RunClaim.Release.CLEAR)) CallEndLog.record(context, SafeLine.of(UnMergeLines.JOURNAL_NOT_CLEARED))
        else UnMergeStuckNotice.cancel(context, mergedName, UnMergeStuckNotice.Why.GONE)
    }

    private const val CARD_STEP = 7
}
