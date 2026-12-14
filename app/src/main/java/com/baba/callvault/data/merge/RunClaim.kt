/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import kotlinx.coroutines.CancellationException
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.db.*
import com.baba.callvault.data.trash.TrashedKeys
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines

internal object RunClaim {
    const val CLAIM_LOCK_WAIT_MS = 30_000L

    sealed interface Request {
        val inputs: List<String>
        val folderNames: Set<String>?
        data class Merge(override val inputs: List<String>, override val folderNames: Set<String>?) : Request
        data class UnMerge(val merged: String, override val folderNames: Set<String>?) : Request {
            override val inputs = listOf(merged)
        }
    }

    class Held(val sources: List<RecordingEntry>, val parts: List<List<MergePartEntry>>, val targets: List<String>,
               val claim: CallBusy.Claim) {
        val key get() = targets.first()
        val names get() = claim.names
    }

    sealed interface Taken {
        data class Ok(val held: Held) : Taken
        data class Refused(val failure: MergeFailure) : Taken
    }

    suspend fun take(context: Context, request: Request): Taken {
        val result = RecordingDeleter.withLockDeadline(CLAIM_LOCK_WAIT_MS) { takeLocked(context, request) }
            ?: Taken.Refused(MergeFailure.BUSY_DELETING)
        if (result is Taken.Refused) CallEndLog.record(context, SafeLine.of(UnMergeLines.CLAIM_REFUSED, Arg.code(result.failure)))
        return result
    }

    private fun base(name: String) = name.substringBeforeLast('.').lowercase()
    private fun safe(name: String) = name.isNotBlank() && !name.startsWith('.') && RunJournal.journalable(name) &&
        name.none { it == '/' || it == 92.toChar() || it.isISOControl() }

    internal suspend fun takeLocked(context: Context, request: Request): Taken {
        val folder = request.folderNames ?: return Taken.Refused(MergeFailure.FOLDER_MISSING)
        val inputs = request.inputs
        if (!inputs.all(::safe)) return Taken.Refused(MergeFailure.NAME_UNAVAILABLE)
        if (inputs.any { CallBusy.phaseOf(it) != null }) return Taken.Refused(MergeFailure.UNMERGE_RUNNING)
        val trash = TrashedKeys.snapshotOrNull(context) ?: return Taken.Refused(MergeFailure.BUSY)
        val db = RecordingDatabase.get(context)
        val pending = db.pendingUserDeleteDao().names().map(::base).toSet()
        val trashed = trash.names.map(::base).toSet()
        if (inputs.any { base(it) in pending }) return Taken.Refused(MergeFailure.BEING_DELETED)
        if (inputs.any { base(it) in trashed }) return Taken.Refused(MergeFailure.NOT_AVAILABLE)
        val rows = db.recordingDao().getAll().associateBy { it.displayName }
        val sources = inputs.map { rows[it] ?: return Taken.Refused(MergeFailure.NOT_AVAILABLE) }
        val dao = db.mergePartDao()
        val parts = inputs.map { dao.partsOf(it) }
        val split = request is Request.UnMerge
        if (split && parts.single().isEmpty()) return Taken.Refused(MergeFailure.NOT_A_MERGE)
        if (sources.indices.any { sources[it].origin == RecordingOrigin.MERGED && parts[it].isEmpty() })
            return Taken.Refused(MergeFailure.INCOMPLETE)
        val leaves = inputs.indices.flatMap { i -> parts[i].map { it.partName }.ifEmpty { listOf(inputs[i]) } }
        if (!leaves.all(::safe)) return Taken.Refused(MergeFailure.NAME_UNAVAILABLE)
        if (!split && leaves.distinctBy(::base).size != leaves.size) return Taken.Refused(MergeFailure.DUPLICATE_PART)
        val used = (folder + rows.keys + dao.allMergedNames() + MergeGuard.protectedNames.value)
            .mapTo(hashSetOf(), ::base).apply { addAll(pending); addAll(trashed) }
        val reserved = dao.allPartNames().groupBy(::base)
        val targets = (if (split) leaves else inputs.take(1)).map { original ->
            val stem = original.substringBeforeLast('.')
            val suffix = original.removePrefix(stem)
            val target = (0..999).firstNotNullOfOrNull { bump ->
                val candidate = if (bump == 0) original else MergeNaming.bumpedStem(stem,bump) + suffix
                val key = base(candidate)
                val own = split && bump == 0 && reserved[key].orEmpty().all { it == original }
                candidate.takeIf { (own || (bump != 0 && key !in reserved)) && key !in used && safe(it) }
            } ?: return Taken.Refused(MergeFailure.NAME_UNAVAILABLE)
            used.add(base(target))
            target
        }
        val kind = if (split) RunJournal.Kind.UNMERGE else RunJournal.Kind.MERGE
        val key = if (split) inputs.single() else targets.single()
        val plan = RunJournal.fileNameOf(kind,key)
        val claim = CallBusy.claim(inputs + targets,plan) ?: return Taken.Refused(MergeFailure.UNMERGE_RUNNING)
        try {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.RUN_CLAIMED, Arg.code(kind)))
            return Taken.Ok(Held(sources,parts,targets,claim))
        } catch (e: CancellationException) {
            CallBusy.release(claim)
            throw e
        } catch (failure: Throwable) {
            CallBusy.release(claim)
            throw failure
        }
    }

    fun release(held: Held): Boolean {
        CallBusy.release(held.claim)
        return true
    }
}
