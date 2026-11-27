/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.CancellationException

/**
 * What happens to a staging document a killed publish left in the user's folder (G16 §2.4 T13, r4 R3-1). Runs in the rescue's temp
 * sweep. It reads the [StagingRegister] and never lists the folder: the external-storage provider hides dot-files from listings, so
 * the register's URI is the only way to find one.
 *
 * Every reading is fresh, and every unknown keeps the document (checklist 5). A document is deleted, by its recorded URI only, when
 * its final document is confirmed (size + content key) or it is a proven orphan (incomplete while its private file is intact, or a
 * failed merge whose inputs are all still catalogued). A complete one with no other copy is FINISHED, never deleted.
 */
class StagingLeftoverSweep(private val env: Env) {

    interface Env {
        /** The document at [uri]; null when it no longer resolves; throws when unknown. */
        fun query(uri: String): StagedPublish.Doc?
        fun contentKey(uri: String, size: Long): String?
        /** The document called [name] in [folder], by document id (a listing only as a fallback); null when none; throws when unknown. */
        fun findByName(folder: String, name: String): String?
        fun delete(uri: String): Boolean
        /** Renames [uri] in its folder; the new URI or null. */
        fun rename(uri: String, name: String): String?
        /** The private file's size, or null when it is gone. */
        fun privateSize(path: String): Long?
        /** Whether the catalog has a row for [name]; null when it cannot be read. */
        suspend fun catalogued(name: String): Boolean?
        /** Catalogues and hands on a finished leftover; see the finish row. */
        suspend fun finish(row: StagingRegister.Row, uri: String, name: String, size: Long)
        fun removeRow(uri: String)
        fun record(line: String)
    }

    data class Report(val rows: Int, val deleted: Int, val finished: Int, val kept: Int, val dropped: Int) {
        val line: String get() = "temp sweep: staging register rows=$rows deleted=$deleted finished=$finished kept=$kept dropped=$dropped"
    }

    private enum class Action { DROP, KEEP, DELETED, FINISHED }

    suspend fun run(rows: List<StagingRegister.Row>, nowMs: Long, minAgeMs: Long = MIN_AGE_MS): Report {
        var deleted = 0; var finished = 0; var kept = 0; var dropped = 0
        val old = rows.filter { nowMs - it.createdAt > minAgeMs }
        for (row in old) {
            when (judge(row)) {
                Action.DROP -> dropped++
                Action.KEEP -> kept++
                Action.DELETED -> deleted++
                Action.FINISHED -> finished++
            }
        }
        return Report(rows.size, deleted, finished, kept + (rows.size - old.size), dropped)
    }

    private suspend fun judge(row: StagingRegister.Row): Action {
        val doc = try {
            env.query(row.uri)
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            return Action.KEEP // unknown: look again next run
        }
        if (doc == null) {
            env.removeRow(row.uri)
            return Action.DROP
        }
        // The URI must still name one of our hidden staging documents; anything else is not ours to touch now.
        if (!RecordingNames.isHiddenStaging(doc.name)) return Action.KEEP
        val key = runCatchingSuspend { env.contentKey(row.uri, doc.size) }.getOrNull() ?: return Action.KEEP
        val finalConfirmed = try { finalConfirmed(row, key) } catch (e: CancellationException) { throw e } catch (e: Exception) { return Action.KEEP }
        if (finalConfirmed) return deleteByUri(row)
        val privateSize = runCatchingSuspend { env.privateSize(row.privatePath) }.getOrElse { return Action.KEEP }
        if (doc.size < row.expectedSize && privateSize == row.expectedSize) return deleteByUri(row)
        if (row.caller == StagingRegister.Caller.MERGE && doc.size < row.expectedSize) {
            val merged = env.catalogued(row.finalName) ?: return Action.KEEP
            val inputs = row.mergeInputs.map { env.catalogued(it) }
            if (!merged && row.mergeInputs.isNotEmpty() && inputs.all { it == true }) return deleteByUri(row)
        }
        val complete = doc.size == row.expectedSize && row.expectedSize > 0L
        val otherCopyGone = if (row.caller == StagingRegister.Caller.MERGE) {
            privateSize == null || row.mergeInputs.any { env.catalogued(it) == false }
        } else {
            privateSize == null
        }
        if (complete && otherCopyGone) return finishLeftover(row, doc.size)
        env.record("temp sweep: a staging document is kept, not proven (caller=${row.caller})")
        return Action.KEEP
    }

    private fun finalConfirmed(row: StagingRegister.Row, key: String): Boolean {
        for (candidate in WaitingPublisher.candidates(row.finalName)) {
            val uri = env.findByName(row.folder, candidate) ?: return false
            val doc = env.query(uri) ?: continue
            if (doc.size == row.expectedSize && env.contentKey(uri, doc.size) == key) return true
        }
        return false
    }

    private fun deleteByUri(row: StagingRegister.Row): Action {
        if (!runCatchingSuspend { env.delete(row.uri) }.getOrDefault(false)) return Action.KEEP
        env.removeRow(row.uri)
        return Action.DELETED
    }

    /** It may be the only copy: renamed to the final name (or the next free one), catalogued with this URI as proof, handed on. */
    private suspend fun finishLeftover(row: StagingRegister.Row, size: Long): Action {
        val name = try {
            WaitingPublisher.freeName(row.finalName) { env.findByName(row.folder, it) != null }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            return Action.KEEP
        }
        val renamed = runCatchingSuspend { env.rename(row.uri, name) }.getOrNull() ?: return Action.KEEP
        env.removeRow(row.uri)
        val given = runCatchingSuspend { env.query(renamed)?.name }.getOrNull() ?: name
        env.finish(row, renamed, given, size)
        env.record(
            "publish: finished a staging file left by a killed publish: ${com.baba.callvault.system.diagnostics.CallEndLog.safeName(given)}" +
                if (row.caller == StagingRegister.Caller.MERGE) " (a merge, catalogued without its merge manifest)" else "",
        )
        return Action.FINISHED
    }

    companion object {
        /** 24 h (M10b). The debug hook `g16_staging_age_ms` shortens it for device run 4. */
        const val MIN_AGE_MS = 24 * 60 * 60_000L
    }
}
