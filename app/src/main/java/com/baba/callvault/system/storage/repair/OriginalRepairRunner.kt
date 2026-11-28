/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.system.storage.repair

import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RepairPendingEntry
import com.baba.callvault.data.recordings.db.RepairSupersededEntry
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.StagingNote
import com.baba.callvault.system.storage.repair.RepairOutcome.Result
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import java.io.File

/**
 * The repair of one 2.5.1 original from the `repair_pending` queue (G02-E2; design §5c, §5d; brief corrections 1, 3, 5).
 *
 * The original document in the user's folder is never modified or deleted here. Its bytes are copied into private storage, repaired
 * by [CutOffRepair] (§3c: always a parser repair, so D17, D18, D19 or D5), and the result is published as a NEW document
 * `"<base> (repaired).m4a"`. Then, each step committed to the private copy's note before the next runs:
 *  catalogued → rekeyed (the user's data moved, idempotently) → sidecars copied → superseded row → `superseded_by` in the original's
 *  sidecar → hand-offs. A crash anywhere resumes at the first step not committed, and never publishes a second copy.
 *
 * Nothing is ever rolled back by a cascading delete (correction 1). If the data truly cannot be moved, BOTH files and the original's
 * data stay, and the card says so. D18, D19 and every FAILED publish nothing, move nothing and add no row.
 */
class OriginalRepairRunner(private val env: Env) {

    interface Env {
        /** Unknown reads as "a call is up". */
        fun callActive(): Boolean
        /** WorkManager stopped this run (not our own call check). */
        fun stopped(): Boolean
        fun elapsedMs(): Long
        fun nowMs(): Long
        fun newId(): String
        fun freeBytes(): Long
        /** `filesDir/repair/originals`: the private copies and their notes. */
        fun workDir(): File
        fun record(line: String)
        fun notice(kind: CutOffRepairRunner.Notice)

        /** The queue, oldest first. Throws when it cannot be read. */
        suspend fun pending(): List<RepairPendingEntry>
        suspend fun savePending(entry: RepairPendingEntry): Boolean
        suspend fun dropPending(name: String): Boolean
        /** Throws when it cannot be read. */
        suspend fun superseded(name: String): RepairSupersededEntry?
        /** The catalog row of [name]; throws when it cannot be read. */
        suspend fun catalogRow(name: String): RecordingEntry?

        /** Copies the document at [uri] into [dest] when it still has [expectedSize] bytes, within its own bound. */
        fun copyOriginal(uri: String, expectedSize: Long, dest: File, allowNonLocal: Boolean): Copy
        /** The document's last-modified time as the provider says it; null when it cannot say. */
        fun documentModifiedMs(uri: String): Long?
        suspend fun repair(raw: File, out: File, original: RepairPendingEntry, documentModifiedMs: Long?, shouldStop: () -> Boolean): RepairOutcome
        fun publish(raw: File, out: File, name: String, mime: String, repairId: String, budgetMs: Long, shouldStop: () -> Boolean): RepairPublish.Result

        suspend fun recordCatalog(name: String, uri: String, size: Long, lastModified: Long): Boolean
        /** Rows of the user's own data held under [name]; null when the database cannot be read. 0 when there is no database. */
        suspend fun dataRows(name: String): Int?
        /** G01's [com.baba.callvault.data.transcripts.TranscriptRekey.rename]. */
        suspend fun rename(from: String, to: String): Boolean
        /** A FAILED transcript with no text under [name] goes back to queued (review E2-1); false when it could not be settled. */
        suspend fun resetFailedTranscript(name: String): Boolean
        /** [com.baba.callvault.data.recordings.RecordingSidecars.copyFor]: true when every folder was done. */
        suspend fun copySidecars(fromAudio: String, toAudio: String): Boolean
        suspend fun markSuperseded(entry: RepairSupersededEntry): Boolean
        /** Writes `superseded_by` into the original's user sidecar; true when every folder that has the original was done. */
        suspend fun writeSupersededBy(original: String, repaired: String): Boolean
        suspend fun handOffs(name: String, uri: String, mime: String)
    }

    enum class Copy { COPIED, GONE, CHANGED, NOT_LOCAL, UNKNOWN }

    /** As [CutOffRepairRunner.Run]: RETRY_CALL / RETRY_LATER are `Result.retry()`; MORE re-kicks; DONE ends. */
    suspend fun runOnce(): CutOffRepairRunner.Run {
        if (env.callActive()) return CutOffRepairRunner.Run.RETRY_CALL
        val queue = com.baba.callvault.utils.runCatchingSuspend { env.pending() }.getOrElse {
            env.record("repair: the queue of 2.5.1 originals could not be read: ${CallEndLog.describe(it)}; tried again later")
            return CutOffRepairRunner.Run.RETRY_LATER
        }
        sweepStrays(queue)
        val entry = queue.firstOrNull { it.state == RepairPendingEntry.PENDING } ?: return CutOffRepairRunner.Run.DONE
        val key = lockFileIn(env.workDir(), entry.originalName)
        if (!RepairLocks.tryLock(key)) {
            env.record("repair: ${CallEndLog.safeName(entry.originalName)} busy (a card action holds it); skipped, tried again later")
            return CutOffRepairRunner.Run.RETRY_LATER
        }
        current = entry.originalName
        val progress = try { one(entry) } finally { current = null; RepairLocks.unlock(key) }
        if (!progress) return CutOffRepairRunner.Run.RETRY_LATER
        val left = com.baba.callvault.utils.runCatchingSuspend { env.pending() }.getOrNull()?.any { it.state == RepairPendingEntry.PENDING } ?: false
        return if (left) CutOffRepairRunner.Run.MORE else CutOffRepairRunner.Run.DONE
    }

    /** Which original this run took, for [onStopped]. */
    @Volatile var current: String? = null
        private set

    /** WorkManager stopped the run that held [name]: one attempt (E6). */
    @LegacyAlwaysOnLine
    suspend fun onStopped(name: String) {
        val e = com.baba.callvault.utils.runCatchingSuspend { env.pending() }.getOrNull()?.firstOrNull { it.originalName == name } ?: return
        env.savePending(e.copy(stops = e.stops + 1, attempts = e.attempts + 1))
        env.record("repair: ${CallEndLog.safeName(name)} result=STOPPED (the system stopped the job); counted as an attempt")
    }

    /** Private copies whose repair id no pending row names any more (a crash after the row went): only our own files. */
    private fun sweepStrays(queue: List<RepairPendingEntry>) {
        val live = queue.filter { it.state == RepairPendingEntry.PENDING }.mapNotNull { it.repairId }.toSet()
        env.workDir().listFiles().orEmpty().forEach { f ->
            if (f.isFile && f.name.substringBefore('.') !in live) f.delete()
        }
    }

    private fun rawFor(id: String) = File(env.workDir(), "$id.m4a")
    private fun outFor(id: String) = File(env.workDir(), "$id.out")

    private suspend fun one(entry: RepairPendingEntry): Boolean {
        val safe = CallEndLog.safeName(entry.originalName)
        val started = env.elapsedMs()
        val sup = com.baba.callvault.utils.runCatchingSuspend { env.superseded(entry.originalName) }.getOrElse { return false }
        val id = entry.repairId
        val raw = id?.let { rawFor(it) }
        val fields = raw?.let { RepairState.fields(it) }
        // Resume (D20): a publish or a later step a crash interrupted is finished, never repeated.
        if (id != null && fields != null && (fields.containsKey(RepairPublish.KEY_REPAIRED) || fields.containsKey(RepairPublish.KEY_PUBLISHING))) {
            val kind = fields[CutOffRepairRunner.KEY_KIND]?.let { k -> Result.entries.firstOrNull { it.name == k } }
            if (kind != null && (fields.containsKey(RepairPublish.KEY_REPAIRED) || outFor(id).isFile)) {
                return steps(entry, id, kind, safe, started, resumed = true)
            }
        }
        if (sup != null) return finish(entry, id, safe, "already superseded")
        val counted = entry.attempts + entry.callCancels / RepairState.CALL_CANCELS_PER_ATTEMPT
        if (counted >= RepairState.MAX_ATTEMPTS) return fail(entry, id, RepairOutcome.Reason.TOO_SLOW, safe, "repair: $safe result=FAILED(TOO_SLOW) after ${RepairState.MAX_ATTEMPTS} attempts; the original is kept as it is")
        // D13: room for the private copy and the output, never a start without it.
        if (env.freeBytes() in 0 until 2 * entry.localSize + CutOffRepairRunner.SPACE_MARGIN_BYTES) {
            env.record("repair: $safe result=NO_SPACE (free storage under twice the recording's size + 10 MiB); waiting, the original is untouched")
            return false
        }
        val newId = id ?: env.newId()
        val withId = entry.copy(repairId = newId)
        if (id == null && !env.savePending(withId)) return false
        val rawFile = rawFor(newId)
        val out = outFor(newId).also { it.delete() }
        rawFile.parentFile?.mkdirs()
        // The note is the step store. One left by an earlier attempt keeps its publish keys, so a half-made copy it names is found
        // and deleted by its URI on the next publish, never left behind.
        val wrote = if (RepairState.fields(rawFile)?.get("name") != null) {
            RepairState.update(rawFile, mapOf(CutOffRepairRunner.KEY_KIND to null))
        } else {
            StagingNote.writeAtomically(StagingNote.fileFor(rawFile), "name=${repairedName(entry.originalName)}\nmime=$MIME\noriginal=${entry.originalName}", durable = true)
        }
        if (!wrote) return false
        when (env.copyOriginal(entry.localUri, entry.localSize, rawFile, entry.userAsked)) {
            Copy.COPIED -> Unit
            Copy.GONE -> return drop(withId, newId, safe, "the original is no longer in the folder; nothing to repair")
            Copy.CHANGED -> return drop(withId, newId, safe, "the original changed since it was found (another size); not repaired as it")
            Copy.NOT_LOCAL -> return drop(withId, newId, safe, "the original is not on this device and the user did not ask; never read")
            Copy.UNKNOWN -> {
                rawFile.delete()
                env.savePending(withId.copy(attempts = withId.attempts + 1))
                env.record("repair: $safe result=WAIT the original could not be read now (UNKNOWN); counted as an attempt, tried again later")
                return false
            }
        }
        val modified = env.documentModifiedMs(entry.localUri)
        var byCall = false
        var byBound = false
        val outcome = env.repair(rawFile, out, withId, modified) {
            when {
                env.callActive() -> { byCall = true; true }
                env.elapsedMs() - started > CutOffRepairRunner.REPAIR_BOUND_MS -> { byBound = true; true }
                env.stopped() -> true
                else -> false
            }
        }
        val line = outcome.line(safe, newId, env.elapsedMs() - started, counted + 1)
        return when (outcome.result) {
            Result.CANCELLED -> {
                rawFile.delete(); out.delete()
                val next = if (byCall) withId.copy(callCancels = withId.callCancels + 1) else withId.copy(attempts = withId.attempts + 1)
                env.record(line + if (byCall) " (a call started)" else if (byBound) " (TIMEOUT: past the ${CutOffRepairRunner.REPAIR_BOUND_MS / 60_000} min bound)" else " (stopped)")
                env.savePending(next)
            }
            Result.PLAYS_AS_IS -> drop(withId, newId, safe, "it plays as it is; nothing to repair")
            Result.NO_AUDIO -> fail(withId, newId, RepairOutcome.Reason.UNKNOWN_DAMAGE, safe, "$line; no audio could be read, the original is kept as it is")
            Result.FAILED -> fail(withId, newId, outcome.reason ?: RepairOutcome.Reason.UNKNOWN_DAMAGE, safe, "$line; the original is kept as it is, nothing published")
            // A 2.5.1 file has no journal, so REPAIRED (lossless) cannot come from it; any repaired copy is the user's to check.
            Result.REPAIRED, Result.REPAIRED_UNVERIFIED, Result.PARTIAL -> {
                env.record(line)
                val kind = if (outcome.result == Result.PARTIAL) Result.PARTIAL else Result.REPAIRED_UNVERIFIED
                if (!RepairState.update(rawFile, mapOf(CutOffRepairRunner.KEY_KIND to kind.name))) { out.delete(); return false }
                steps(withId, newId, kind, safe, started, resumed = false)
            }
        }
    }

    /** §5c steps 2-7, each committed to the note before the next; every one is idempotent. False: not settled, tried again later. */
    @LegacyAlwaysOnLine
    private suspend fun steps(entry: RepairPendingEntry, id: String, kind: Result, safe: String, started: Long, resumed: Boolean): Boolean {
        val raw = rawFor(id)
        val out = outFor(id)
        val f0 = RepairState.fields(raw) ?: return false
        val target = f0["name"] ?: return false
        val budget = maxOf(CutOffRepairRunner.PUBLISH_FLOOR_MS, CutOffRepairRunner.REPAIR_BOUND_MS - (env.elapsedMs() - started))
        val published = env.publish(raw, out, target, MIME, id, budget) { env.callActive() || env.stopped() }
        if (published is RepairPublish.Result.Retry) {
            if (!out.isFile && RepairState.fields(raw)?.get(RepairPublish.KEY_REPAIRED) == null) {
                // The repaired copy is gone (the user deleted it) and its output too: forget this publish and repair again.
                RepairState.update(raw, PUBLISH_KEYS.associateWith { null } + (CutOffRepairRunner.KEY_KIND to null))
                env.record("repair: $safe id=$id the repaired copy and its output are gone before the steps finished; repaired again")
                return true
            }
            env.record("repair: $safe id=$id result=WAIT publish not settled (${published.why}); the original is untouched, tried again later")
            return false
        }
        published as RepairPublish.Result.Published
        val name = published.name
        val flag = { k: String -> RepairState.fields(raw)?.get(k) == "1" }
        val commit = { k: String -> RepairState.update(raw, mapOf(k to "1")) }
        // 3. The library entry, at the original's time.
        if (!flag(STEP_CATALOGUED)) {
            val row = com.baba.callvault.utils.runCatchingSuspend { env.catalogRow(entry.originalName) }.getOrElse { return false }
            val size = RepairState.fields(raw)?.get(RepairPublish.KEY_REPAIRED_SIZE)?.toLongOrNull() ?: return false
            if (!env.recordCatalog(name, published.uri, size, row?.lastModified ?: env.nowMs())) return false
            if (!commit(STEP_CATALOGUED)) return false
        }
        // 4. The user's data, moved by G01's rename. Idempotent by what is ACTUALLY there (correction 5: rename's true is no proof).
        if (!flag(STEP_REKEYED)) {
            when (moveData(entry.originalName, name)) {
                // A failed attempt that moved with the data must not stop the copy that now plays from transcribing (E2-1).
                Move.MOVED -> if (!env.resetFailedTranscript(name) || !commit(STEP_REKEYED)) return false
                Move.UNKNOWN -> {
                    env.record("repair: $safe id=$id the data move could not be read or did not settle; tried again later, nothing deleted")
                    return false
                }
                Move.BLOCKED -> return keptBoth(entry, id, safe)
            }
        }
        // 5. The sidecars, copied (never moved) while the original still exists.
        if (!flag(STEP_SIDECARS)) {
            if (!env.copySidecars(entry.originalName, name) || !commit(STEP_SIDECARS)) {
                env.record("repair: $safe id=$id the sidecars could not all be copied yet; tried again later")
                return false
            }
        }
        // 6. The superseded mark: the library and the user sidecar leave the original out; its row stays, so no rescan re-adds it.
        if (!flag(STEP_SUPERSEDED)) {
            val row = com.baba.callvault.utils.runCatchingSuspend { env.catalogRow(entry.originalName) }.getOrElse { return false }
            val mark = RepairSupersededEntry(
                originalName = entry.originalName,
                originalLocalUri = row?.localUri, originalLocalSize = row?.localSizeBytes,
                originalDriveUri = row?.driveUri, originalDriveSize = row?.driveSizeBytes,
                repairedName = name, repairId = id, confirmed = false, at = env.nowMs(), partial = kind == Result.PARTIAL,
            )
            if (!env.markSuperseded(mark) || !commit(STEP_SUPERSEDED)) return false
        }
        if (!flag(STEP_SUPERSEDED_BY)) {
            if (!env.writeSupersededBy(entry.originalName, name) || !commit(STEP_SUPERSEDED_BY)) {
                env.record("repair: $safe id=$id the original's sidecar could not be marked yet; tried again later")
                return false
            }
        }
        // 7. The hand-offs every saved call gets: waveform length, Drive copy, transcription when on.
        if (!flag(RepairState.KEY_HANDED_OFF)) {
            com.baba.callvault.utils.runCatchingSuspend { env.handOffs(name, published.uri, MIME) }
                .onFailure { env.record("repair: $safe the hand-offs failed: ${CallEndLog.describe(it)}; the copy is saved") }
            commit(RepairState.KEY_HANDED_OFF)
        }
        env.record("repair: $safe id=$id result=${if (resumed) "RESUMED " else ""}$kind published as a new copy; the original is kept until the user deletes it")
        if (RepairState.fields(raw)?.get(RepairState.KEY_NOTICED) != id) {
            env.notice(if (kind == Result.PARTIAL) CutOffRepairRunner.Notice.PARTIAL else CutOffRepairRunner.Notice.UNVERIFIED)
            RepairState.update(raw, mapOf(RepairState.KEY_NOTICED to id))
        }
        return finish(entry, id, safe, null)
    }

    private enum class Move { MOVED, UNKNOWN, BLOCKED }

    /**
     * The data move, idempotent (correction 1). Read what is there FIRST: nothing under the original is "moved" (a resume after the
     * move, or nothing to move); data under both is a true conflict that [com.baba.callvault.data.transcripts.TranscriptRekey]
     * refuses, so both stay. After a rename the counts are read again, because its `true` alone proves nothing (correction 5).
     */
    private suspend fun moveData(from: String, to: String): Move {
        val before = env.dataRows(from) ?: return Move.UNKNOWN
        if (before == 0) return Move.MOVED
        val targetBefore = env.dataRows(to) ?: return Move.UNKNOWN
        if (targetBefore > 0) return Move.BLOCKED
        env.rename(from, to)
        val after = env.dataRows(from) ?: return Move.UNKNOWN
        val target = env.dataRows(to) ?: return Move.UNKNOWN
        return if (after == 0 && target > 0) Move.MOVED else Move.UNKNOWN
    }

    /** The data stayed with the original because the repaired copy already has its own: both files and both data sets stay. */
    @LegacyAlwaysOnLine
    private suspend fun keptBoth(entry: RepairPendingEntry, id: String, safe: String): Boolean {
        val saved = env.savePending(entry.copy(state = RepairPendingEntry.FAILED_PREFIX + REKEY, repairId = null))
        env.record("repair: $safe id=$id result=FAILED(REKEY) the repaired copy already holds data of its own, so the original's star, tags, notes and transcript were NOT moved; both files and both sets of data are kept")
        if (saved) { cleanPrivate(id); env.notice(CutOffRepairRunner.Notice.FAILED) }
        return saved
    }

    @LegacyAlwaysOnLine
    private suspend fun fail(entry: RepairPendingEntry, id: String?, reason: RepairOutcome.Reason, safe: String, line: String): Boolean {
        val saved = env.savePending(entry.copy(state = RepairPendingEntry.FAILED_PREFIX + reason.name, repairId = null))
        env.record(line + if (saved) "" else "; its state could not be written, it stays pending")
        if (saved) { id?.let { cleanPrivate(it) }; env.notice(CutOffRepairRunner.Notice.FAILED) }
        return saved
    }

    @LegacyAlwaysOnLine
    private suspend fun drop(entry: RepairPendingEntry, id: String?, safe: String, why: String): Boolean {
        val dropped = env.dropPending(entry.originalName)
        env.record("repair: $safe $why; taken off the repair queue" + if (dropped) "" else " (the queue row could not be removed; tried again later)")
        if (dropped) id?.let { cleanPrivate(it) }
        return dropped
    }

    /** The private files go first, the queue row last: a crash between leaves a superseded original whose row the next run drops. */
    @LegacyAlwaysOnLine
    private suspend fun finish(entry: RepairPendingEntry, id: String?, safe: String, why: String?): Boolean {
        id?.let { cleanPrivate(it) }
        val dropped = env.dropPending(entry.originalName)
        if (why != null) env.record("repair: $safe $why; taken off the repair queue")
        return dropped
    }

    private fun cleanPrivate(id: String) {
        outFor(id).delete()
        StagingNote.deleteWithNote(rawFor(id))
        StagingNote.fileFor(rawFor(id)).delete()
    }

    companion object {
        const val MIME = "audio/mp4"
        private val PUBLISH_KEYS = listOf(
            RepairPublish.KEY_PUBLISHING, RepairPublish.KEY_PUBLISHING_AT, RepairPublish.KEY_EXPECTED, RepairPublish.KEY_PUBLISH_NAME,
            RepairPublish.KEY_PUBLISHING_URI, RepairPublish.KEY_REPAIRED, RepairPublish.KEY_REPAIRED_SIZE,
        )
        const val DIR = "originals"
        const val REKEY = "REKEY"
        const val STEP_CATALOGUED = "catalogued"
        const val STEP_REKEYED = "rekeyed"
        const val STEP_SIDECARS = "sidecars"
        const val STEP_SUPERSEDED = "superseded"
        const val STEP_SUPERSEDED_BY = "supersededBy"

        /** The per-original lock the runner and the card's actions share ([RepairLocks] keys on the path; no file is made). */
        fun lockFileIn(workDir: File, name: String): File = File(workDir, "lock_" + name.hashCode().toUInt().toString(16))

        /** `call.m4a` → `call (repaired).m4a`. */
        fun repairedName(original: String): String {
            val dot = original.lastIndexOf('.').takeIf { it > 0 } ?: return "$original (repaired)"
            return original.substring(0, dot) + " (repaired)" + original.substring(dot)
        }
    }
}
