/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines
import kotlinx.coroutines.CancellationException

/**
 * What happens to a staging document a killed publish left in the user's folder (G16 §2.4 T13, r4 R3-1; round 2). Runs in the
 * rescue worker AFTER its rescue loop, so a hung provider never delays saving a cut-off call. It reads the [StagingRegister] and
 * never lists the folder for it: the external-storage provider hides dot-files from listings, so the register is the only handle.
 *
 * Every reading is fresh, every provider call is bounded by the [Env], and every unknown keeps the document (checklist 5). A
 * document is deleted, by its recorded URI only, when its final document is confirmed (size + content key) or it is a proven orphan
 * (incomplete while its private file is intact, or a failed merge whose inputs are all still catalogued). A complete one with no
 * other copy is FINISHED, never deleted. A call starting stops the run before the next delete or rename (round 2, L2). A kept row
 * backs off: 1 h, 6 h, 24 h, then daily.
 */
class StagingLeftoverSweep(private val env: Env) {

    interface Env {
        /** The document at [uri]; null when it no longer resolves; throws when unknown. */
        fun query(row: StagingRegister.Row, uri: String): StagedPublish.Doc?
        fun contentKey(row: StagingRegister.Row, uri: String, size: Long): String?
        /** The document called [name] in the row's folder; null when none; throws when unknown (never "not found"). */
        fun findByName(row: StagingRegister.Row, name: String): String?
        fun delete(row: StagingRegister.Row, uri: String): Boolean
        /** Renames [uri] in its folder; the new URI or null. */
        fun rename(row: StagingRegister.Row, uri: String, name: String): String?
        /** Whether a timed-out write of this row's publish still holds its slot. */
        fun writeRunning(row: StagingRegister.Row): Boolean
        /** Whether a timed-out create of this row's publish still holds its slot (round 3, general L1). */
        fun createRunning(row: StagingRegister.Row): Boolean
        /** Round 3 (M2): wakes G02-E's repair worker, which owns a repaired copy (rekey, `repair_superseded`); never finished here. */
        fun handBackRepair(row: StagingRegister.Row)
        /** The private file's size, or null when it is gone. */
        fun privateSize(path: String): Long?
        /** Whether the catalog has a row for [name]; null when it cannot be read. */
        suspend fun catalogued(name: String): Boolean?

        /**
         * BabApps #582 D11 (F1): whether a merge or un-merge holds [finalName] now (HELD or UNKNOWN), asked under the delete lock. The
         * default keeps: an Env that cannot ask never lets a merge's hidden copy be finished or removed under its run.
         */
        suspend fun mergeHeld(finalName: String): Boolean = true
        /** Catalogues and hands on a finished leftover; see the finish row. */
        suspend fun finish(row: StagingRegister.Row, uri: String, name: String, size: Long)
        fun removeRow(row: StagingRegister.Row)
        fun stageRow(row: StagingRegister.Row, uri: String)
        fun keepRow(row: StagingRegister.Row, nextJudgeAt: Long)
        /** A call is up (or the state cannot be read): stop before the next delete or rename. */
        fun callUp(): Boolean
        fun elapsedMs(): Long
        fun record(line: SafeLine)
    }

    data class Report(val rows: Int, val deleted: Int, val finished: Int, val kept: Int, val dropped: Int, val left: Int) {
        val line: SafeLine get() = SafeLine.of(
            RescueLines.TEMP_SWEEP_REGISTER_PASS, Arg.count(rows), Arg.count(deleted), Arg.count(finished), Arg.count(kept), Arg.count(dropped), Arg.count(left),
        )
    }

    private enum class Action { DROP, KEEP, DELETED, FINISHED, STOP, HANDED_BACK }

    suspend fun run(rows: List<StagingRegister.Row>, nowMs: Long, minAgeMs: Long = MIN_AGE_MS, live: Set<String> = emptySet()): Report {
        var deleted = 0; var finished = 0; var kept = 0; var dropped = 0
        val due = rows.filter { StagingRegister.needsWork(it, nowMs, minAgeMs, live) }
        val start = env.elapsedMs()
        var judged = 0
        for (row in due) {
            if (judged >= MAX_ROWS || env.elapsedMs() - start >= BUDGET_MS) break
            judged++
            when (judgeOrKeep(row)) {
                Action.DROP -> dropped++
                Action.KEEP, Action.HANDED_BACK -> { kept++; keep(row, nowMs) }
                Action.DELETED -> deleted++
                Action.FINISHED -> finished++
                Action.STOP -> break
            }
        }
        return Report(rows.size, deleted, finished, kept, dropped, left = rows.size - deleted - finished - dropped - kept)
    }

    /**
     * The backoff (1 h, 6 h, 24 h, daily). Round 3 (general L4): a row unchanged for [STALE_MS] is no longer re-judged (it stays
     * in the register, its document kept), with one always-on line, so a row no reading can settle never wakes the rescue daily.
     */
    private fun keep(row: StagingRegister.Row, nowMs: Long) {
        if (nowMs - row.createdAt > STALE_MS) {
            env.keepRow(row, Long.MAX_VALUE)
            env.record(SafeLine.of(RescueLines.SWEEP_KEPT_STALE, Arg.code(row.caller)))
        } else {
            env.keepRow(row, nowMs + StagingRegister.backoffMs(row.kept + 1))
        }
    }

    private suspend fun judgeOrKeep(row: StagingRegister.Row): Action = try {
        judge(row)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Action.KEEP // any unknown keeps it
    }

    private suspend fun judge(row: StagingRegister.Row): Action {
        if (env.writeRunning(row)) return Action.KEEP // its late write may still be landing: never touched under it
        val uri = row.uri ?: run {
            if (env.createRunning(row)) return Action.KEEP // the create may still land: never drop its row under it
            // A create whose answer never came: the budgeted by-name lookup is only ever made here, never on a call path.
            val found = env.findByName(row, row.hiddenName) ?: run { env.removeRow(row); return Action.DROP }
            env.stageRow(row, found)
            found
        }
        val doc = env.query(row, uri) ?: run { env.removeRow(row); return Action.DROP }
        if (row.state == StagingRegister.State.DIRECT) return judgeDirect(row, uri, doc)
        // An earlier attempt whose owner published a newer one: only ever removed by its URI, never finished.
        if (row.state == StagingRegister.State.SUPERSEDED) {
            return if (RecordingNames.isHiddenStaging(doc.name)) deleteByUri(row, uri) else { env.removeRow(row); Action.DROP }
        }
        // Round 3 (general L4): the URI no longer names a hidden staging document (renamed, on a stable-id provider, after a failed
        // row removal): nothing is left to clean, so the row goes and the document is not touched.
        if (!RecordingNames.isHiddenStaging(doc.name)) { env.removeRow(row); return Action.DROP }
        val key = env.contentKey(row, uri, doc.size) ?: return Action.KEEP
        if (finalConfirmed(row, key)) return deleteByUri(row, uri)
        val privateSize = env.privateSize(row.privatePath)
        if (doc.size < row.expectedSize && privateSize == row.expectedSize) return deleteByUri(row, uri)
        if (row.caller == StagingRegister.Caller.MERGE && doc.size < row.expectedSize) {
            val merged = env.catalogued(row.finalName) ?: return Action.KEEP
            val inputs = row.mergeInputs.map { env.catalogued(it) }
            if (!merged && row.mergeInputs.isNotEmpty() && inputs.all { it == true }) return deleteByUri(row, uri)
        }
        // BabApps #582 D11 (F1): a merge's hidden copy is never finished here (that would catalogue a duplicate merged call or un-hide a
        // part). Held by a run (or unknown): kept, the run or its resume removes it by URI; free: removed by its URI.
        if (row.caller == StagingRegister.Caller.MERGE) {
            if (env.mergeHeld(row.finalName)) {
                env.record(SafeLine.of(com.baba.callvault.utils.safelog.templates.UnMergeLines.SWEEP_KEPT_MERGE_HELD))
                return Action.KEEP
            }
            return deleteByUri(row, uri)
        }
        val complete = doc.size == row.expectedSize && row.expectedSize > 0L
        val otherCopyGone = if (row.caller == StagingRegister.Caller.MERGE) {
            privateSize == null || row.mergeInputs.any { env.catalogued(it) == false }
        } else {
            privateSize == null
        }
        if (complete && otherCopyGone) {
            // Round 3 (M2): a repaired copy is G02-E's to publish (rekey, sidecars, `repair_superseded`): never finished here.
            if (row.caller == StagingRegister.Caller.REPAIR) { env.handBackRepair(row); return Action.HANDED_BACK }
            return finishLeftover(row, uri, doc.size)
        }
        env.record(SafeLine.of(RescueLines.SWEEP_KEPT_UNPROVEN, Arg.code(row.caller)))
        return Action.KEEP
    }

    /**
     * Round 3 (L2): the direct path's document under the FINAL name. Incomplete while its private copy is intact → deleted by its
     * URI; complete → it is a published file (the rescan or its owner catalogues it), so the row goes; anything else is kept.
     */
    private fun judgeDirect(row: StagingRegister.Row, uri: String, doc: StagedPublish.Doc): Action {
        if (doc.size == row.expectedSize) { env.removeRow(row); return Action.DROP }
        if (doc.size < row.expectedSize && env.privateSize(row.privatePath) == row.expectedSize) return deleteByUri(row, uri)
        return Action.KEEP
    }

    private fun finalConfirmed(row: StagingRegister.Row, key: String): Boolean {
        for (candidate in WaitingPublisher.candidates(row.finalName)) {
            val uri = env.findByName(row, candidate) ?: return false
            val doc = env.query(row, uri) ?: continue
            if (doc.size == row.expectedSize && env.contentKey(row, uri, doc.size) == key) return true
        }
        return false
    }

    private fun deleteByUri(row: StagingRegister.Row, uri: String): Action {
        if (env.callUp()) return Action.STOP
        if (!runCatching { env.delete(row, uri) }.getOrDefault(false)) return Action.KEEP
        env.removeRow(row)
        return Action.DELETED
    }

    /** It may be the only copy: renamed to the final name (or the next free one), catalogued with this URI as proof, handed on. */
    private suspend fun finishLeftover(row: StagingRegister.Row, uri: String, size: Long): Action {
        val name = WaitingPublisher.freeName(row.finalName) { env.findByName(row, it) != null }
        if (env.callUp()) return Action.STOP
        val renamed = runCatchingSuspend { env.rename(row, uri, name) }.getOrNull() ?: return Action.KEEP
        env.removeRow(row)
        val given = runCatchingSuspend { env.query(row, renamed)?.name }.getOrNull() ?: name
        env.finish(row, renamed, given, size)
        env.record(
            SafeLine.of(
                RescueLines.SWEEP_FINISHED_LEFT, Arg.recording(given),
                Arg.line(SafeLine.of(if (row.caller == StagingRegister.Caller.MERGE) RescueLines.SWEEP_FINISHED_MERGE_NOTE else RescueLines.CUTOFF_NOTHING)),
            ),
        )
        return Action.FINISHED
    }

    companion object {
        /** 24 h (M10b). The debug hook `g16_staging_age_ms` shortens it for device run 4. */
        const val MIN_AGE_MS = 24 * 60 * 60_000L

        /** Round 2: the whole sweep's budget per run; rows left over wait for the next run. */
        const val BUDGET_MS = 30_000L

        /** Round 2: at most this many rows judged per run. */
        const val MAX_ROWS = 50

        /** Round 3 (general L4): a row older than this is no longer re-judged. */
        const val STALE_MS = 30L * 24 * 60 * 60_000L
    }
}
