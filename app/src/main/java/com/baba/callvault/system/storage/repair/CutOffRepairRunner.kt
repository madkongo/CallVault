/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.system.storage.repair

import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.repair.RepairOutcome.Result
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import java.io.File

/**
 * One run of the serial repair worker (G02-E §4a, §5d): takes the oldest pending raw that is not locked and not live, repairs it under
 * its lock within [REPAIR_BOUND_MS], and publishes the result crash-safely. Pure orchestration over [Env], so the queue, the attempt
 * cap, single-flight and the publish order run on the JVM. [CutOffRepairWorker] is the WorkManager shell around it.
 */
class CutOffRepairRunner(private val env: Env) {

    interface Env {
        /** Unknown reads as "a call is up" (waiting costs nothing; touching a live call's audio could). */
        fun callActive(): Boolean
        /** Moves raws from `filesDir/unfinished_recordings` into waiting storage as pending (the third raw location). */
        fun adoptUnfinished()
        fun waitingFiles(): List<File>
        fun isLive(file: File): Boolean
        fun freeBytes(): Long
        fun elapsedMs(): Long
        fun repairDir(): File
        suspend fun repair(raw: File, out: File, shouldStop: () -> Boolean): RepairOutcome
        /** The crash-safe publish of [out] for [raw] ([RepairPublish] over the folder and the raw's note). */
        fun publish(raw: File, out: File, name: String, mime: String, repairId: String, budgetMs: Long, shouldStop: () -> Boolean): RepairPublish.Result
        /** Library entry, length, health record and hand-offs of a cut-off (as the rescue does), for the published copy. */
        suspend fun afterPublished(raw: File, uri: String, name: String, mime: String)
        fun notice(kind: Notice)
        /** WorkManager stopped this run (not our own call check). */
        fun stopped(): Boolean
        fun newId(): String
        fun record(line: String)
        /** Asks the waiting publisher to look again (a raw that plays as it is). */
        fun kickPublisher()

        /** Deletes the raw, its note and journal (a seam for tests). */
        fun deleteRaw(raw: File): Boolean = RepairState.deleteRaw(raw)

        /** Writes the raw's final repair state (a seam for tests). */
        fun setState(raw: File, state: String): Boolean = RepairState.update(raw, mapOf(RepairState.KEY to state))
    }

    enum class Notice { REPAIRED, FAILED, UNVERIFIED, PARTIAL }

    enum class Run {
        /** A call is up: `Result.retry()` before anything was taken. */
        RETRY_CALL,
        /** Nothing (more) to do now. */
        DONE,
        /** This run made progress (the raw's state changed) and more raws are pending: kick the worker again. */
        MORE,
        /**
         * This run took a raw but could not move it on (no space, a publish not settled, the raw changing, a busy lock, a note that
         * could not be written): `Result.retry()`, with WorkManager's backoff. Never an immediate re-kick (Kotlin review H1).
         */
        RETRY_LATER,
    }

    /** Which raw this run took, for [onStopped]. */
    @Volatile var current: File? = null
        private set

    suspend fun runOnce(): Run {
        if (env.callActive()) return Run.RETRY_CALL
        com.baba.callvault.utils.runCatchingSuspend { ClockChangeLog.rotateIfNeeded(env.repairDir()) }
        com.baba.callvault.utils.runCatchingSuspend { env.adoptUnfinished() }.onFailure { env.record("repair: moving unfinished recordings into waiting failed: ${CallEndLog.describe(it)}") }
        val files = env.waitingFiles()
        val pending = RepairQueue.pending(files, RepairState::state, RepairLocks::isLocked, env::isLive)
        val raw = pending.firstOrNull() ?: return Run.DONE
        if (!RepairLocks.tryLock(raw)) {
            env.record("repair: ${CallEndLog.safeName(raw.name)} busy (another repair holds it); skipped, tried again later")
            return Run.RETRY_LATER
        }
        current = raw
        val progress = try {
            one(raw)
        } finally {
            current = null
            RepairLocks.unlock(raw)
        }
        // MORE only after progress: a raw that could not move on would otherwise be taken again at once, back to back (H1).
        if (!progress) return Run.RETRY_LATER
        val left = RepairQueue.pending(env.waitingFiles(), RepairState::state, RepairLocks::isLocked, env::isLive)
        return if (left.isNotEmpty()) Run.MORE else Run.DONE
    }

    /** WorkManager stopped the run that held [raw]: one attempt (E6). */
    fun onStopped(raw: File) {
        val f = RepairState.fields(raw) ?: return
        RepairState.update(raw, mapOf(
            RepairState.KEY_STOPS to ((f[RepairState.KEY_STOPS]?.toIntOrNull() ?: 0) + 1).toString(),
            RepairState.KEY_ATTEMPTS to ((f[RepairState.KEY_ATTEMPTS]?.toIntOrNull() ?: 0) + 1).toString(),
        ))
        env.record("repair: ${CallEndLog.safeName(raw.name)} result=STOPPED (the system stopped the job); counted as an attempt")
    }

    /** Repairs [raw]; true when its on-disk state moved on (progress), false when it stays as it was (try later). */
    private suspend fun one(raw: File): Boolean {
        val safe = CallEndLog.safeName(raw.name)
        val f = RepairState.fields(raw) ?: return false
        val name = f["name"] ?: return false
        val mime = f["mime"] ?: return false
        val started = env.elapsedMs()
        val attempt = RepairState.countedAttempts(f) + 1
        // D20: a publish a crash interrupted is finished first, never repeated.
        val resumeId = f[RepairState.KEY_ID]
        val kind = f[KEY_KIND]?.let { k -> Result.entries.firstOrNull { it.name == k } }
        if (resumeId != null && kind != null && (f.containsKey(RepairPublish.KEY_REPAIRED) || f.containsKey(RepairPublish.KEY_PUBLISHING))) {
            val tmp = tmpFor(resumeId)
            if (f.containsKey(RepairPublish.KEY_REPAIRED) || tmp.isFile) {
                return publishAndFinish(raw, tmp, name, mime, resumeId, kind, safe, started, attempt, resumed = true)
            }
            // The repaired file is gone before the copy was settled: forget the publish and repair again.
            RepairState.update(raw, PUBLISH_KEYS.associateWith { null } + (KEY_KIND to null))
        }
        if (RepairState.countedAttempts(f) >= RepairState.MAX_ATTEMPTS) {
            return finishFailed(raw, RepairOutcome.Reason.TOO_SLOW, safe, "repair: $safe result=FAILED(TOO_SLOW) after ${RepairState.MAX_ATTEMPTS} attempts; the raw file is kept")
        }
        // D13: never start without room for the output.
        if (env.freeBytes() in 0 until raw.length() + SPACE_MARGIN_BYTES) {
            env.record("repair: $safe result=NO_SPACE (free storage under the recording's size + 10 MiB); waiting, the raw file is kept")
            return false
        }
        val id = resumeId ?: env.newId().also { if (!RepairState.update(raw, mapOf(RepairState.KEY_ID to it))) return false }
        val out = tmpFor(id).also { it.parentFile?.mkdirs(); it.delete() }
        val sizeBefore = raw.length()
        val mtimeBefore = raw.lastModified()
        var byCall = false
        var byBound = false
        val outcome = env.repair(raw, out) {
            when {
                env.callActive() -> { byCall = true; true }
                env.elapsedMs() - started > REPAIR_BOUND_MS -> { byBound = true; true }
                env.stopped() -> true
                else -> false
            }
        }
        val elapsed = env.elapsedMs() - started
        val line = { o: RepairOutcome -> o.line(safe, id, elapsed, attempt) }
        return when (outcome.result) {
            Result.CANCELLED -> {
                out.delete()
                val fresh = RepairState.fields(raw) ?: return false
                val change = if (byCall) RepairState.KEY_CALL_CANCELS else RepairState.KEY_ATTEMPTS
                val counted = RepairState.update(raw, mapOf(change to ((fresh[change]?.toIntOrNull() ?: 0) + 1).toString()))
                env.record(line(outcome) + if (byCall) " (a call started)" else if (byBound) " (TIMEOUT: past the ${REPAIR_BOUND_MS / 60_000} min bound)" else " (stopped)")
                counted
            }
            Result.NO_AUDIO -> {
                val removed = RepairState.deleteRaw(raw)
                env.record(line(outcome) + if (removed) "; it holds no audio, removed" else "; it holds no audio, but could not be removed")
                removed
            }
            Result.FAILED -> {
                out.delete()
                finishFailed(raw, outcome.reason ?: RepairOutcome.Reason.UNKNOWN_DAMAGE, safe, line(outcome))
            }
            Result.PLAYS_AS_IS -> {
                out.delete()
                // It plays as it is (D1, or the D2 fallback): the waiting publisher saves it, unchanged, like any cut-off.
                val handed = RepairState.update(raw, mapOf(RepairState.KEY to null))
                env.record(line(outcome) + "; it plays as it is, handed to the waiting publisher")
                env.kickPublisher()
                handed
            }
            Result.REPAIRED, Result.REPAIRED_UNVERIFIED, Result.PARTIAL -> {
                // D15: the raw changed while it was being repaired (still being written): discard and wait.
                if (raw.length() != sizeBefore || raw.lastModified() != mtimeBefore) {
                    out.delete()
                    env.record(line(outcome).replace("result=${outcome.result}", "result=WAIT") + " (the raw changed during the repair)")
                    return false
                }
                env.record(line(outcome))
                if (!RepairState.update(raw, mapOf(KEY_KIND to outcome.result.name))) { out.delete(); return false }
                publishAndFinish(raw, out, name, mime, id, outcome.result, safe, started, attempt, resumed = false)
            }
        }
    }

    /** True when the raw's state moved on (published and finished); false when the publish did not settle. */
    @LegacyAlwaysOnLine
    private suspend fun publishAndFinish(
        raw: File, out: File, name: String, mime: String, id: String, kind: Result, safe: String, started: Long, attempt: Int, resumed: Boolean,
    ): Boolean {
        // The folder steps get what is left of the attempt's bound (decision 2026-11-27), never less than the floor.
        val budget = maxOf(PUBLISH_FLOOR_MS, REPAIR_BOUND_MS - (env.elapsedMs() - started))
        val published = env.publish(raw, out, name, mime, id, budget) { env.callActive() || env.stopped() }
        if (published is RepairPublish.Result.Retry) {
            // D14: the folder is not usable or a step is unknown: the raw stays (pending), the output stays for the resume.
            env.record("repair: $safe id=$id result=WAIT publish not settled (${published.why}); the raw file is kept, tried again later")
            return false
        }
        published as RepairPublish.Result.Published
        val f = RepairState.fields(raw) ?: return false
        if (f[RepairState.KEY_HANDED_OFF] != "1") {
            com.baba.callvault.utils.runCatchingSuspend { env.afterPublished(raw, published.uri, published.name, mime) }
                .onFailure { env.record("repair: $safe the library entry or hand-offs failed: ${CallEndLog.describe(it)}; the copy is saved") }
            RepairState.update(raw, mapOf(RepairState.KEY_HANDED_OFF to "1"))
        }
        if (kind == Result.REPAIRED) {
            // D2/D3 only: the published file holds every sample the raw held. The raw goes last.
            out.delete()
            noticeOnce(raw, id, Notice.REPAIRED)
            val removed = env.deleteRaw(raw)
            env.record("repair: $safe id=$id result=${if (resumed) "RESUMED " else ""}REPAIRED published; the raw file ${if (removed) "was removed" else "could not be removed and stays; tried again later"}")
            // A raw that could not be removed is no progress (Kotlin L1): retried later, the notice not repeated.
            return removed
        }
        // D17/D5: the raw stays until the user taps "Sounds right". No timed clean-up anywhere.
        val state = if (kind == Result.PARTIAL) RepairState.PARTIAL else RepairState.UNVERIFIED
        val wrote = env.setState(raw, state)
        if (wrote) out.delete()
        env.record("repair: $safe id=$id result=${if (resumed) "RESUMED " else ""}$kind published; the raw file is kept until the user checks it" + if (wrote) "" else "; its state could not be written, tried again later")
        noticeOnce(raw, id, if (kind == Result.PARTIAL) Notice.PARTIAL else Notice.UNVERIFIED)
        return wrote
    }

    /** Posts [notice] once per repair id (stored in the note), so a retry after a failed last step never repeats it (Kotlin L1). */
    private fun noticeOnce(raw: File, id: String, notice: Notice) {
        if (RepairState.fields(raw)?.get(RepairState.KEY_NOTICED) == id) return
        env.notice(notice)
        RepairState.update(raw, mapOf(RepairState.KEY_NOTICED to id))
    }

    @LegacyAlwaysOnLine
    private fun finishFailed(raw: File, reason: RepairOutcome.Reason, safe: String, line: String): Boolean {
        val wrote = RepairState.update(raw, mapOf(RepairState.KEY to RepairState.FAILED_PREFIX + reason.name))
        env.record(line + if (wrote) "" else "; its state could not be written, it stays pending")
        if (wrote) env.notice(Notice.FAILED)
        return wrote
    }

    private fun tmpFor(id: String) = File(env.repairDir(), "rep_$id.tmp")

    companion object {
        /** One attempt's bound: under WorkManager's 10-minute limit. Past it the attempt is cancelled and counted (D10). */
        const val REPAIR_BOUND_MS = 8 * 60_000L
        const val SPACE_MARGIN_BYTES = 10L * 1024 * 1024
        /** The least the publish's folder steps get, even late in an attempt (a resume runs with the full bound). */
        const val PUBLISH_FLOOR_MS = 60_000L
        const val KEY_KIND = "repairKind"
        private val PUBLISH_KEYS = listOf(
            RepairPublish.KEY_PUBLISHING, RepairPublish.KEY_PUBLISHING_AT, RepairPublish.KEY_EXPECTED, RepairPublish.KEY_PUBLISH_NAME,
            RepairPublish.KEY_PUBLISHING_URI, RepairPublish.KEY_REPAIRED, RepairPublish.KEY_REPAIRED_SIZE,
        )
    }
}
