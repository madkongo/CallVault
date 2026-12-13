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
import com.baba.callvault.data.merge.MergeFormat
import com.baba.callvault.data.merge.MergeResume
import com.baba.callvault.data.merge.RunClaim
import com.baba.callvault.data.merge.RunJournal
import com.baba.callvault.data.merge.RunRoute
import com.baba.callvault.data.merge.UnMergeRows
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.StagingRegister
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * "Stop" on the Home card (BabApps #582, design D12): the way out of any journal no live run holds. It never deletes audio that is not
 * also somewhere else: a part's truncated copy may go only because its audio is still inside the merged call.
 */
internal object RunStop {

    /** What Stop tells the person. */
    enum class Told { UNMERGE_KEPT, UNMERGE_LEFT_UNPROVEN, MERGE_UNDONE, MERGE_KEPT, DAMAGED_REMOVED, FAILED, GONE, BUSY }

    data class Result(val told: Told, val leftUnproven: Int = 0)

    /** Test seam for the world: a document's frame count, or -1 when it cannot be read. */
    internal var frameCountOf: (Context, Uri) -> Int = { context, uri ->
        runCatching { context.contentResolver.openFileDescriptor(uri, "r")!!.use { MergeFormat.frameCount(it.fileDescriptor) } }.getOrDefault(-1)
    }

    suspend fun stop(context: Context, kind: RunJournal.Kind, key: String): Result = withContext(NonCancellable) {
        val held = when (val taken = RunClaim.take(context, RunClaim.Request.Takeover(kind, key))) {
            is RunClaim.Taken.Ok -> taken.held
            is RunClaim.Taken.Refused -> return@withContext Result(Told.BUSY)
            RunClaim.Taken.Gone -> return@withContext Result(Told.GONE)
        }
        var verdict = RunClaim.Release.KEEP
        val retired: Set<String> = emptySet()
        try {
            val j = RunJournal.find(context.filesDir, kind, key) ?: return@withContext Result(Told.GONE)
            val result = if (kind == RunJournal.Kind.MERGE) stopMerge(context, j) else stopUnMerge(context, j)
            if (result.told != Told.FAILED) verdict = RunClaim.Release.CLEAR
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.STOP_FAILED, Arg.cls(e)))
            Result(Told.FAILED)
        } finally {
            if (RunClaim.release(context, held, verdict)) {
                val first = if (kind == RunJournal.Kind.MERGE) listOf(key) else held.journal.namesOf(RunJournal.Role.PART)
                RunRoute.afterRelease(context, held.names, retired, first)
                if (kind == RunJournal.Kind.UNMERGE) UnMergeStuckNotice.cancel(context, key, UnMergeStuckNotice.Why.ENDED)
            }
        }
    }

    /** Merge (D12): below CATALOGUED the rollback (its guard refusing keeps everything as it is); at CATALOGUED the merge is kept. */
    private suspend fun stopMerge(context: Context, j: RunJournal.Journal): Result {
        if (j.step >= RunJournal.Step.CATALOGUED) {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.RUN_STOPPED, Arg.code(j.kind), Arg.count(0), Arg.count(0), Arg.count(0)))
            return Result(Told.MERGE_KEPT)
        }
        val undo = MergeResume.rollback(context, j)
        if (!undo.refused && !undo.complete) return Result(Told.FAILED).also { CallEndLog.record(context, SafeLine.of(UnMergeLines.STOP_FAILED, Arg.code(j.kind))) }
        CallEndLog.record(context, SafeLine.of(UnMergeLines.RUN_STOPPED, Arg.code(j.kind), Arg.count(0), Arg.count(0), Arg.count(if (undo.keptDoc) 1 else 0)))
        return Result(Told.MERGE_UNDONE)
    }

    /**
     * Un-merge (D12, F5): each part line whose part has no row: a whole document is catalogued (its original origin and date); a document
     * at a journaled URI that is not whole is ours and goes by that URI; a by-name document of a PENDING part that is not whole is kept
     * and told. Then the hidden staging documents go by URI. The merged call stays with its manifest.
     */
    private suspend fun stopUnMerge(context: Context, j: RunJournal.Journal): Result {
        val db = RecordingDatabase.get(context)
        val manifest = db.mergePartDao().partsOf(j.key).associateBy { it.partName }
        val byName = if (j.parts.any { it.value == null }) MergeResume.folderDocs(context).orEmpty() else emptyMap()
        var catalogued = 0
        var removed = 0
        var unproven = 0
        for ((partName, recorded) in j.parts) {
            val part = manifest[partName] ?: continue
            if (db.recordingDao().findByName(partName) != null) continue
            val doc = recorded?.let(Uri::parse) ?: byName[partName] ?: continue
            when {
                frameCountOf(context, doc) == part.frameCount -> {
                    if (!catalogue(context, part, doc)) {
                        CallEndLog.record(context, SafeLine.of(UnMergeLines.STOP_FAILED, Arg.code(j.kind)))
                        return Result(Told.FAILED)
                    }
                    catalogued++
                }
                recorded != null -> if (MergeResume.deleteByUri(context, recorded)) {
                    removed++
                    CallEndLog.record(context, SafeLine.of(UnMergeLines.PARTIAL_PART_REMOVED))
                } else unproven++
                else -> unproven++
            }
        }
        for (hidden in j.partHidden.values) {
            if (MergeResume.deleteByUri(context, hidden.uri)) runCatchingSuspend { StagingRegister.of(context).remove(hidden.publishId, durable = false) }
        }
        if (unproven > 0) CallEndLog.record(context, SafeLine.of(UnMergeLines.STOP_LEFT_UNPROVEN, Arg.count(unproven)))
        CallEndLog.record(context, SafeLine.of(UnMergeLines.RUN_STOPPED, Arg.code(j.kind), Arg.count(catalogued), Arg.count(removed), Arg.count(unproven)))
        return Result(if (unproven > 0) Told.UNMERGE_LEFT_UNPROVEN else Told.UNMERGE_KEPT, unproven)
    }

    private suspend fun catalogue(context: Context, part: MergePartEntry, doc: Uri): Boolean =
        runCatchingSuspend { UnMergeRows.catalogueParts(context, listOf(part), listOf(doc)) == null }.getOrDefault(false)

    /** Stop on a DAMAGED row (D16): the quarantined file goes, so its names are released. */
    suspend fun stopDamaged(context: Context, fileName: String): Result = withContext(NonCancellable) {
        val gone = RecordingDeleter.withDeleteLock { RunJournal.deleteFile(context.filesDir, fileName) }
        if (!gone) return@withContext Result(Told.FAILED).also { CallEndLog.record(context, SafeLine.of(UnMergeLines.RUN_JOURNAL_NOT_CLEARED)) }
        CallEndLog.record(context, SafeLine.of(UnMergeLines.RUN_STOPPED, Arg.code(Damaged.DAMAGED), Arg.count(0), Arg.count(0), Arg.count(0)))
        Result(Told.DAMAGED_REMOVED)
    }

    /** The kind word of a DAMAGED row's stop line. */
    enum class Damaged { DAMAGED }
}
