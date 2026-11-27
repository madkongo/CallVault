/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger

/**
 * Prompt starts without LINEAR back-off (G10 §3.9, H9).
 *
 * WorkManager 2.10.0 delays a LINEAR retry by `backoffDelay x runAttemptCount`, capped at 5 h (`WorkSpec.kt:428-431`,
 * `calculateNextRunTime`), so a run that deferred to another run waits longer after every deferral. When what it waited
 * for is over (a run left the gate, the heavy-model permit was released, a call ended, the app started), the kick builds
 * the waiting request again from its tags (§3.1) with REPLACE, which starts it now with a fresh back-off.
 *
 * Kick guard (r2 N1, binding): a request is kicked only when EVERY retry it had was a deferral
 * (`TranscriptionDeferrals.count == runAttemptCount`). One that ever retried for a 429, a 5xx, a network error or a
 * timeout keeps its back-off, any Retry-After honoured through it, its `runAttemptCount` and its real-attempt budget (C70).
 *
 * | Read | Kick? |
 * |---|---|
 * | count == runAttemptCount (all deferrals) | yes |
 * | count < runAttemptCount (a real failure) | no |
 * | the count unreadable | no |
 * | runAttemptCount == 0 | no (nothing to reset) |
 * | a tap chain of more than one request (r2 M8) | no: REPLACE would drop the follow-up redo; line `kick skipped: chain` |
 * | the work list UNREAD | nothing; line `kick skipped: work list unread` |
 *
 * Taps and after-call runs only: the sweep has its own retry, 2.5.1 work cannot be rebuilt (§3.10), and the summaries'
 * side is G10-D's. Held runs (G10-C) are released through their own store.
 */
internal object TranscriptionKick {

    private const val TAG = "CV:TranscriptionKick"

    /** The kick job's unique name: triggers on hot paths only enqueue it; the query runs in the job. */
    const val JOB_NAME = "cv_transcription_kick"
    const val KEY_REASON = "reason"

    /** The reason a [Interrupt.SystemStop] carries when a kick replaces a request that turned RUNNING meanwhile. */
    const val KICK = "KICK"

    enum class Reason { PERMIT_RELEASE, GATE_LEAVE, CALL_END, APP_START }

    /** Test seam for the trigger side: records the request instead of enqueueing the job. */
    @VisibleForTesting
    internal var requester: (Context, Reason) -> Unit = ::enqueueJob

    /**
     * Asks for a kick. Non-blocking (one enqueue, no query), so it is safe on the call-end path, inside a permit release
     * or a gate leave. Never throws.
     */
    fun request(context: Context, reason: Reason) {
        runCatching { requester(context.applicationContext, reason) }
            .onFailure { AppLogger.w(TAG, "A kick could not be queued (${reason.name}): ${it.javaClass.simpleName}") }
    }

    private fun enqueueJob(context: Context, reason: Reason) {
        val job = OneTimeWorkRequestBuilder<TranscriptionKickWorker>()
            .setInputData(workDataOf(KEY_REASON to reason.name))
            .build()
        // APPEND_OR_REPLACE: a trigger that comes while a kick runs gets its own pass after it, never lost.
        WorkManager.getInstance(context).enqueueUniqueWork(JOB_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, job)
    }

    @Volatile private var installed: Installed? = null

    private class Installed(val permit: () -> Unit, val gate: () -> Unit)

    /** Wires the permit-release and gate-leave triggers, once per process (CallVaultApplication.onCreate). */
    @Synchronized
    fun install(context: Context) {
        if (installed != null) return
        val app = context.applicationContext
        val hooks = Installed(
            permit = { request(app, Reason.PERMIT_RELEASE) },
            gate = { request(app, Reason.GATE_LEAVE) },
        )
        HeavyModelPermit.addReleaseHook(hooks.permit)
        TranscriptionRunGate.addLeaveHook(hooks.gate)
        installed = hooks
    }

    @VisibleForTesting
    @Synchronized
    fun uninstallForTest() {
        installed?.let {
            HeavyModelPermit.removeReleaseHook(it.permit)
            TranscriptionRunGate.removeLeaveHook(it.gate)
        }
        installed = null
        requester = ::enqueueJob
    }

    /**
     * One kick: blocking (bounded WorkManager reads), so off the main thread only. Returns how many requests were kicked.
     */
    fun kick(context: Context, reason: Reason): Int {
        val work = TranscriptionWorkList.byTag(context, TranscriptionScheduler.TAG_RUN) ?: run {
            CallEndLog.record(context, "kick skipped: work list unread")
            return 0
        }
        val kicked = work.count { info -> kickable(context, info) && rebuild(context, info) }
        if (kicked > 0) AppLogger.i(TAG, "Kicked $kicked waiting transcription request(s) (${reason.name})")
        return kicked
    }

    private fun kickable(context: Context, info: WorkInfo): Boolean {
        if (info.state != WorkInfo.State.ENQUEUED || info.runAttemptCount == 0) return false
        val tags = TranscriptionTags.parse(info.tags)
        if (tags.name == null || (tags.kind != TranscriptionTags.Kind.TAP && tags.kind != TranscriptionTags.Kind.AFTER_CALL)) return false
        val deferrals = TranscriptionDeferrals.countOrNull(context, info.id) ?: run {
            AppLogger.i(TAG, "kick skipped: deferral count unreadable")
            return false
        }
        // Fewer deferrals than attempts: at least one real failure (429, 5xx, network, timeout). Its back-off is the server's.
        return deferrals == info.runAttemptCount
    }

    /** REPLACE under the request's own unique name, when it is the only unfinished request there. */
    private fun rebuild(context: Context, info: WorkInfo): Boolean {
        val tags = TranscriptionTags.parse(info.tags)
        val name = tags.name ?: return false
        val (unique, members) = uniqueWorkOf(context, info, tags.kind, name) ?: return false
        val unfinished = members.filterNot { it.state.isFinished }
        if (unfinished.size > 1) {
            CallEndLog.record(context, "kick skipped: chain")
            return false
        }
        if (unfinished.singleOrNull()?.id != info.id) return false
        // The rare race: it turned RUNNING after the read. REPLACE cancels it; its token ends resumable, never as a user Stop.
        EngineRuns.interruptWork(info.id, Interrupt.SystemStop(KICK))
        TranscriptionScheduler.enqueueRebuilt(context, unique, tags)
        TranscriptionDeferrals.clear(context, info.id)
        return true
    }

    /** The unique name [info] was enqueued under, with its members, among the names a request of this kind can have. */
    private fun uniqueWorkOf(context: Context, info: WorkInfo, kind: TranscriptionTags.Kind?, name: String): Pair<String, List<WorkInfo>>? {
        val own = if (kind == TranscriptionTags.Kind.AFTER_CALL) TranscriptionScheduler.AFTER_CALL_WORK_PREFIX else TranscriptionControl.TAP_WORK_PREFIX
        val parked = TranscriptionScheduler.PARKED_WORK_PREFIX + TranscriptionParking.Parked(name, null, false, null, false).key
        for (unique in listOf(own + name, parked)) {
            val members = TranscriptionWorkList.byUniqueName(context, unique) ?: return null
            if (members.any { it.id == info.id }) return unique to members
        }
        return null
    }
}

/** Runs one [TranscriptionKick.kick] off every hot path. Never retries: the next trigger, or the next app start, kicks again. */
class TranscriptionKickWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val reason = inputData.getString(TranscriptionKick.KEY_REASON)
            ?.let { r -> TranscriptionKick.Reason.entries.firstOrNull { it.name == r } }
            ?: TranscriptionKick.Reason.APP_START
        runCatching { TranscriptionKick.kick(applicationContext, reason) }
            .onFailure { AppLogger.w("CV:TranscriptionKick", "A kick failed: ${it.javaClass.simpleName}") }
        return Result.success()
    }
}
