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
import androidx.work.CoroutineWorker
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.sync.withLock
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg

/**
 * Prompt starts without a growing back-off (G10 §3.9, H9; the back-offs are EXPONENTIAL since BabApps #576, they were LINEAR).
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
 * Taps, after-call runs and summaries (G10-D §6.1, `cv_summary_all`): the sweep has its own retry and 2.5.1 work cannot be
 * rebuilt (§3.10). A summary's deferrals are its own `summary:<id>` entries; it is always single-member (KEEP), so it is
 * REPLACEd under `cv_summary_run:<name>`. Held runs (G10-C) are released through their own store: [kick] calls
 * [TranscriptionHolds.release] first for CALL_END, COOLED, SAVER_OFF and MODEL_READY (the runs held for a missing model, #576).
 */
internal object TranscriptionKick {

    private const val TAG = "CV:TranscriptionKick"

    /** The kick job's unique name: triggers on hot paths only enqueue it; the query runs in the job. */
    const val JOB_NAME = "cv_transcription_kick"
    const val KEY_REASON = "reason"

    /** The reason a [Interrupt.SystemStop] carries when a kick replaces a request that turned RUNNING meanwhile. */
    const val KICK = "KICK"

    const val KEY_SELF = "self"

    /**
     * What happened, and so which deferral causes it resolved (G10-B r2, H1). A request is kicked only when its last
     * deferral's cause is in [resolves]; every other cause keeps WorkManager's back-off. CATALOG_UNREAD and STORE_UNREAD are
     * resolved by no trigger as such, only by a read that succeeds now ([TranscriptionKick.readsNow]).
     */
    enum class Reason(val resolves: Set<TranscriptionDeferrals.Cause>) {
        /** A transcription waiting on a summary, and a summary waiting on the permit (G10-D, N2-133). */
        PERMIT_RELEASE(setOf(TranscriptionDeferrals.Cause.SUMMARY, TranscriptionDeferrals.Cause.PERMIT)),
        GATE_LEAVE(setOf(TranscriptionDeferrals.Cause.BUSY)),
        /** A call ended (or the audio mode went back to NORMAL): CALL holds are released (G10-C), and a yield's back-off. */
        CALL_END(setOf(TranscriptionDeferrals.Cause.YIELD)),
        /** The thermal listener saw the phone below SEVERE: HOT holds are released (G10-C), and a hot deferral's back-off. */
        COOLED(setOf(TranscriptionDeferrals.Cause.HOT)),
        /** Battery Saver went off: SAVER holds are released (G10-C). No deferral waits for it. */
        SAVER_OFF(emptySet()),
        MODEL_READY(setOf(TranscriptionDeferrals.Cause.MODEL_MISSING)),
        /** A new process: no other run holds the gate or the model any more, and a system stop's process is gone. */
        APP_START(
            setOf(
                TranscriptionDeferrals.Cause.BUSY, TranscriptionDeferrals.Cause.SUMMARY, TranscriptionDeferrals.Cause.SYSTEM_STOP,
                TranscriptionDeferrals.Cause.PERMIT,
                // A kicked run that still yields reads RunYield at its start and is held, never polled (G10-C).
                TranscriptionDeferrals.Cause.HOT, TranscriptionDeferrals.Cause.YIELD,
            ),
        ),
    }

    /** Test seam for the trigger side: records the request instead of enqueueing the job. */
    @VisibleForTesting
    internal var requester: (Context, Reason, java.util.UUID?) -> Unit = ::enqueueJob

    /**
     * Ordering between a kick's REPLACE and a Stop's cancels (r2 L2): a Stop takes it around its cancels, a kick around its
     * re-read and REPLACE, so a Stop always wins: either it cancels the rebuilt request, or the kick sees the old one gone.
     */
    val stopOrder = kotlinx.coroutines.sync.Mutex()

    /**
     * Asks for a kick. Non-blocking (one enqueue, no query), so it is safe on the call-end path, inside a permit release
     * or a gate leave. [self] is the work that triggered it (a gate leave's own run), which is never rebuilt. Never throws.
     */
    fun request(context: Context, reason: Reason, self: java.util.UUID? = null) {
        runCatching { requester(context.applicationContext, reason, self) }
            .onFailure { AppLogger.w(TAG, "A kick could not be queued (${reason.name}): ${it.javaClass.simpleName}") }
    }

    private fun enqueueJob(context: Context, reason: Reason, self: java.util.UUID?) {
        val job = OneTimeWorkRequestBuilder<TranscriptionKickWorker>()
            .setInputData(workDataOf(KEY_REASON to reason.name, KEY_SELF to self?.toString()))
            .build()
        // APPEND_OR_REPLACE: a trigger that comes while a kick runs gets its own pass after it, never lost.
        WorkManager.getInstance(context).enqueueUniqueWork(JOB_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, job)
    }

    @Volatile private var installed: Installed? = null

    private class Installed(
        val permit: () -> Unit,
        val gate: (java.util.UUID?) -> Unit,
        /** Held strongly: SharedPreferences keeps its listeners weakly. */
        val prefsListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener,
        val prefs: android.content.SharedPreferences,
    )

    /**
     * The settings that can make an engine ready with nothing else announcing it (BabApps #576): the chosen model tier, the
     * language (with TinyASR it decides which file runs), the service, the consent.
     */
    private val ENGINE_SETTING_KEYS = setOf(
        com.baba.callvault.data.AppPreferences.Key.TRANSCRIPTION_MODEL_ID.id,
        com.baba.callvault.data.AppPreferences.Key.TRANSCRIPTION_LANGUAGE.id,
        com.baba.callvault.data.AppPreferences.Key.TRANSCRIPTION_SERVICE.id,
        com.baba.callvault.data.AppPreferences.Key.TRANSCRIPTION_CLOUD_CONSENT.id,
    )

    /** Wires the permit-release and gate-leave triggers, once per process (CallVaultApplication.onCreate). */
    @Synchronized
    fun install(context: Context) {
        if (installed != null) return
        val app = context.applicationContext
        // ONE place for "the engine settings changed" (BabApps #576): a tier that is already installed, a service chosen, a consent
        // given are announced by no download or import, and every screen that sets them (Settings, the wizard) goes through the
        // preferences. A change asks the held runs again; the release itself checks that an engine is really ready, so a tier that is
        // not installed, or a service without its key, releases nothing. A write of the same value is no change and fires nothing.
        val prefs = app.getSharedPreferences(com.baba.callvault.data.AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in ENGINE_SETTING_KEYS) request(app, Reason.MODEL_READY)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        val hooks = Installed(
            permit = { request(app, Reason.PERMIT_RELEASE) },
            gate = { self -> request(app, Reason.GATE_LEAVE, self) },
            prefsListener = listener,
            prefs = prefs,
        )
        HeavyModelPermit.addReleaseHook(hooks.permit)
        TranscriptionRunGate.addLeaveHook(hooks.gate)
        // The carrier service's late finish gives the notice back after the call-end kick ran (G10-C r2, M1).
        com.baba.callvault.services.recording.SharedStatusNotice.onRecordingsReleased = { request(app, Reason.CALL_END) }
        installed = hooks
    }

    @VisibleForTesting
    @Synchronized
    fun uninstallForTest() {
        installed?.let {
            it.prefs.unregisterOnSharedPreferenceChangeListener(it.prefsListener)
            HeavyModelPermit.removeReleaseHook(it.permit)
            TranscriptionRunGate.removeLeaveHook(it.gate)
            com.baba.callvault.services.recording.SharedStatusNotice.onRecordingsReleased = null
        }
        installed = null
        requester = ::enqueueJob
        stampsRead = defaultStampsRead
        resetGateGapForTest()
    }

    /**
     * One kick: bounded WorkManager reads, so off the main thread only. Returns how many requests were kicked. [self] (the
     * run whose gate leave asked for it) is never rebuilt: a run does not kick itself (r2 H1).
     */
    suspend fun kick(context: Context, reason: Reason, self: java.util.UUID? = null): Int {
        // Held runs first (G10-C §4.2): they are released through their own store, whatever the work list says.
        // Model holds of calls that were deleted meanwhile go first, so no run is queued for a call that is gone (BabApps #576).
        if (reason == Reason.MODEL_READY || reason == Reason.APP_START) {
            com.baba.callvault.utils.runCatchingSuspend { TranscriptionHolds.pruneDeletedModelHolds(context) }
                .onFailure { AppLogger.w(TAG, "Deleted model holds not dropped (${reason.name}): ${it.javaClass.simpleName}") }
        }
        holdTrigger(reason)?.let { trigger ->
            com.baba.callvault.utils.runCatchingSuspend { TranscriptionHolds.release(context, trigger) }
                .onFailure { AppLogger.w(TAG, "Held runs not released (${reason.name}): ${it.javaClass.simpleName}") }
        }
        val kicked = kickTranscriptions(context, reason, self) + kickSummaries(context, reason)
        return kicked
    }

    private suspend fun kickTranscriptions(context: Context, reason: Reason, self: java.util.UUID?): Int {
        val work = TranscriptionWorkList.byTag(context, TranscriptionScheduler.TAG_RUN) ?: run {
            CallEndLog.record(context, SafeLine.of(LibraryLines.KICK_SKIPPED_WORK_LIST_UNREAD))
            return 0
        }
        // A gate leave wakes ONE waiting run, and not twice within the minimum gap (BabApps #576): the run it wakes may itself end
        // and leave, so waking every waiter each time multiplied into a loop. The others keep WorkManager's back-off and are woken
        // by the next leave. A leave inside the gap is DELAYED to the end of the gap, never dropped, so a waiting run is not left on
        // its back-off (up to 5 h) because two runs ended close together.
        val oneAtATime = reason == Reason.GATE_LEAVE
        var claim: GapClaim.Claimed? = null
        if (oneAtATime) {
            when (val c = claimGap(gateClock())) {
                is GapClaim.Wait -> {
                    delayGateKick(context, c.remainingMs)
                    return 0
                }
                is GapClaim.Claimed -> claim = c
            }
        }
        // A waiting tap first: it is what the user is looking at; an after-call run waits for the next leave.
        val ordered = if (oneAtATime) work.sortedBy { if (TranscriptionTags.parse(it.tags).kind == TranscriptionTags.Kind.TAP) 0 else 1 } else work
        var kicked = 0
        for (info in ordered) {
            if (info.id != self && kickable(context, info, reason) && rebuild(context, info)) kicked++
            if (oneAtATime && kicked > 0) break
        }
        // Nothing woken: the gap is not started (a leave that found no waiter does not hold back the next one).
        if (claim != null && kicked == 0) lastGateKickAtMs.compareAndSet(claim.stamp, claim.prior)
        if (kicked > 0) AppLogger.i(TAG, "Kicked $kicked waiting transcription request(s) (${reason.name})")
        return kicked
    }

    /** The shortest time between two gate-leave kicks that woke something. */
    const val GATE_KICK_MIN_GAP_MS = 15_000L

    /** Test seam: the clock of the gate gap (elapsed realtime, so a clock change cannot open or close it). */
    @VisibleForTesting
    @Volatile
    internal var gateClock: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    /** When the last gate-leave kick that may have woken a run happened; [Long.MIN_VALUE] before the first. */
    private val lastGateKickAtMs = java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE)

    private sealed interface GapClaim {
        /** The gap had passed and this kick now owns it: [stamp] is what was written, [prior] what it replaced. */
        data class Claimed(val stamp: Long, val prior: Long) : GapClaim

        /** The gap has [remainingMs] left. */
        data class Wait(val remainingMs: Long) : GapClaim
    }

    /** Check and stamp as ONE atomic step: two gate leaves at once cannot both pass the gap. */
    private fun claimGap(now: Long): GapClaim {
        while (true) {
            val last = lastGateKickAtMs.get()
            if (last != Long.MIN_VALUE && now - last < GATE_KICK_MIN_GAP_MS) return GapClaim.Wait(GATE_KICK_MIN_GAP_MS - (now - last))
            if (lastGateKickAtMs.compareAndSet(last, now)) return GapClaim.Claimed(now, last)
        }
    }

    /** The delayed kick that is already queued (its end, on [gateClock]); a second leave inside the same gap adds none. */
    @Volatile
    private var delayedUntilMs = Long.MIN_VALUE

    /**
     * Queues the one delayed kick for the end of the gap. Synchronised, so two leaves cannot both queue one. [delayedUntilMs] is set only
     * after an enqueue that really queued, and the always-on line is written after it too: a failed enqueue says so, leaves the mark
     * unset and the next leave tries again (BabApps #576 M1, a kick is never dropped and never reported as delayed when it is not).
     */
    @Synchronized
    private fun delayGateKick(context: Context, remainingMs: Long) {
        val now = gateClock()
        if (now < delayedUntilMs) return
        val queued = runCatching { delayedRequester(context.applicationContext, remainingMs) }
            .onFailure { AppLogger.w(TAG, "The delayed kick could not be queued: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
        if (!queued) {
            CallEndLog.record(context, SafeLine.of(LibraryLines.KICK_DELAY_NOT_QUEUED, Arg.count(remainingMs.toInt())))
            return
        }
        delayedUntilMs = now + remainingMs
        CallEndLog.record(context, SafeLine.of(LibraryLines.KICK_DELAYED_BY_GAP, Arg.count(remainingMs.toInt())))
    }

    /** The delayed kick has started: it is no longer waiting, so a leave inside the gap that follows queues the next one. */
    @Synchronized
    internal fun delayedKickStarted() {
        delayedUntilMs = Long.MIN_VALUE
    }

    /** Test seam: queues one GATE_LEAVE kick to run after the given delay (ms); true when it was really queued. */
    @VisibleForTesting
    internal var delayedRequester: (Context, Long) -> Boolean = ::enqueueDelayed

    @VisibleForTesting
    internal fun enqueueDelayed(context: Context, delayMs: Long): Boolean {
        val job = OneTimeWorkRequestBuilder<TranscriptionKickWorker>()
            .setInitialDelay(delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_REASON to Reason.GATE_LEAVE.name, KEY_DELAYED to true))
            .build()
        // APPEND_OR_REPLACE, never KEEP: the delayed kick that calls this may itself be RUNNING (it ran late, in Doze, after an immediate
        // leave took the gap), and KEEP would drop the new one with the old one still in the queue. Appended, it starts its delay when
        // the running one ends, and a waiting one is simply followed by it.
        WorkManager.getInstance(context).enqueueUniqueWork(JOB_NAME_DELAYED, ExistingWorkPolicy.APPEND_OR_REPLACE, job)
        return true
    }

    /** Marks the input of the delayed kick, which clears [delayedUntilMs] when it starts. */
    const val KEY_DELAYED = "delayed"

    /** The delayed gate kick's own unique name (its own queue: it must not wait behind, or replace, an immediate kick). */
    const val JOB_NAME_DELAYED = "cv_transcription_kick_delayed"

    @VisibleForTesting
    internal fun resetGateGapForTest() {
        lastGateKickAtMs.set(Long.MIN_VALUE)
        delayedUntilMs = Long.MIN_VALUE
        gateClock = { android.os.SystemClock.elapsedRealtime() }
        delayedRequester = ::enqueueDelayed
    }

    /**
     * The summaries' half (G10-D §6.1, §3.9): a waiting summary whose every retry was a deferral this trigger resolved is
     * built again from its tags with REPLACE, so it starts now with a fresh back-off. Its own read: an UNREAD list kicks
     * no summary, and the transcription half is unaffected.
     */
    private suspend fun kickSummaries(context: Context, reason: Reason): Int {
        val work = TranscriptionWorkList.byTag(context, com.baba.callvault.summary.SummaryScheduler.TAG_ALL) ?: run {
            CallEndLog.record(context, SafeLine.of(LibraryLines.KICK_SKIPPED_SUMMARY_LIST_UNREAD))
            return 0
        }
        var kicked = 0
        for (info in work) if (summaryKickable(context, info, reason) && rebuildSummary(context, info)) kicked++
        if (kicked > 0) AppLogger.i(TAG, "Kicked $kicked waiting summary request(s) (${reason.name})")
        return kicked
    }

    private suspend fun summaryKickable(context: Context, info: WorkInfo, reason: Reason): Boolean {
        if (info.state != WorkInfo.State.ENQUEUED || info.runAttemptCount == 0) return false
        val request = com.baba.callvault.summary.SummaryScheduler.requestOf(info.tags) ?: return false
        val deferrals = TranscriptionDeferrals.summaryCountOrNull(context, info.id) ?: run {
            AppLogger.i(TAG, "kick skipped: summary deferral count unreadable")
            return false
        }
        if (deferrals != info.runAttemptCount) return false
        val cause = TranscriptionDeferrals.summaryLastCause(context, info.id) ?: return false
        return cause in reason.resolves || readsNow(context, cause, request.displayName)
    }

    /** REPLACE under the summary's own unique name, when it is the only unfinished request there. Under [stopOrder]. */
    private suspend fun rebuildSummary(context: Context, info: WorkInfo): Boolean = stopOrder.withLock {
        val request = com.baba.callvault.summary.SummaryScheduler.requestOf(info.tags) ?: return@withLock false
        val unique = com.baba.callvault.summary.SummaryScheduler.workNameFor(request.displayName)
        // Read under the lock: a Stop that cancelled it first leaves nothing unfinished, so nothing is rebuilt (r2 L2).
        val members = TranscriptionWorkList.byUniqueName(context, unique) ?: return@withLock false
        if (members.filterNot { it.state.isFinished }.singleOrNull()?.id != info.id) return@withLock false
        beforeReplace()
        EngineRuns.interruptWork(info.id, Interrupt.SystemStop(KICK))
        com.baba.callvault.summary.SummaryScheduler.rebuildFrom(context, request)
        TranscriptionDeferrals.clearSummary(context, info.id)
        true
    }

    /** Which held runs a kick reason releases (the app start re-checks every reason itself, in TranscriptionAppStart). */
    private fun holdTrigger(reason: Reason): TranscriptionHolds.Trigger? = when (reason) {
        Reason.CALL_END -> TranscriptionHolds.Trigger.CALL_END
        Reason.COOLED -> TranscriptionHolds.Trigger.COOLED
        Reason.SAVER_OFF -> TranscriptionHolds.Trigger.SAVER_OFF
        Reason.MODEL_READY -> TranscriptionHolds.Trigger.MODEL_READY
        else -> null
    }

    private suspend fun kickable(context: Context, info: WorkInfo, reason: Reason): Boolean {
        if (info.state != WorkInfo.State.ENQUEUED || info.runAttemptCount == 0) return false
        val tags = TranscriptionTags.parse(info.tags)
        val name = tags.name ?: return false
        if (tags.kind != TranscriptionTags.Kind.TAP && tags.kind != TranscriptionTags.Kind.AFTER_CALL) return false
        val deferrals = TranscriptionDeferrals.countOrNull(context, info.id) ?: run {
            AppLogger.i(TAG, "kick skipped: deferral count unreadable")
            return false
        }
        // Fewer deferrals than attempts: at least one real failure (429, 5xx, network, timeout). Its back-off is the server's.
        if (deferrals != info.runAttemptCount) return false
        // Only a cause this trigger resolved (r2 H1). An unknown cause (none recorded, unreadable) is never kicked.
        val cause = TranscriptionDeferrals.lastCause(context, info.id) ?: return false
        return cause in reason.resolves || readsNow(context, cause, name)
    }

    /** An unreadable catalog or store is resolved only by a read of it that succeeds NOW; a failed read leaves the back-off. */
    private suspend fun readsNow(context: Context, cause: TranscriptionDeferrals.Cause, name: String): Boolean = when (cause) {
        TranscriptionDeferrals.Cause.CATALOG_UNREAD -> RenameForwarding.catalogContains(context, name) != null
        // A deferral is cleared only by a read of what failed (BabApps #576, A-6). STORE_UNREAD comes from the transcript read, the
        // language read and the delete-stamp read, which are different tables: all of them must answer now, or a kick rebuilt a
        // run whose own failure had not cleared, and it deferred again with a fresh back-off.
        TranscriptionDeferrals.Cause.STORE_UNREAD -> storeReads(context, name) && stampsRead(context)
        else -> false
    }

    /** Test seam for "the delete-stamp table answers now" (the read both runs and summaries make before they start). */
    @VisibleForTesting
    internal val defaultStampsRead: suspend (Context) -> Boolean = { c ->
        com.baba.callvault.utils.runCatchingSuspend { DeleteStamps.maxId(c) }.getOrNull().let { it != null && it !is DeleteStamps.Unread }
    }

    @VisibleForTesting
    internal var stampsRead: suspend (Context) -> Boolean = defaultStampsRead

    /** Test seam: runs between the re-read and the REPLACE, the window a concurrent Stop must not slip into (r2 L2). */
    @VisibleForTesting
    internal var beforeReplace: suspend () -> Unit = {}

    /** Test seam for "the transcript store answers now". */
    @VisibleForTesting
    internal var storeReads: suspend (Context, String) -> Boolean = { c, n ->
        com.baba.callvault.utils.runCatchingSuspend {
            com.baba.callvault.data.transcripts.db.TranscriptDatabase.get(c).transcriptDao().findTranscript(n)
        }.isSuccess
    }

    /** REPLACE under the request's own unique name, when it is the only unfinished request there. Under [stopOrder]. */
    private suspend fun rebuild(context: Context, info: WorkInfo): Boolean = stopOrder.withLock {
        val tags = TranscriptionTags.parse(info.tags)
        val name = tags.name ?: return@withLock false
        // Read under the lock: a Stop that cancelled it first leaves no unfinished member, so nothing is rebuilt (r2 L2).
        val (unique, members) = uniqueWorkOf(context, info, tags.kind, name) ?: return@withLock false
        val unfinished = members.filterNot { it.state.isFinished }
        if (unfinished.size > 1) {
            CallEndLog.record(context, SafeLine.of(LibraryLines.KICK_SKIPPED_CHAIN))
            return@withLock false
        }
        if (unfinished.singleOrNull()?.id != info.id) return@withLock false
        beforeReplace()
        // The rare race: it turned RUNNING after the read. REPLACE cancels it; its token ends resumable, never as a user Stop.
        EngineRuns.interruptWork(info.id, Interrupt.SystemStop(KICK))
        TranscriptionScheduler.enqueueRebuilt(context, unique, tags)
        TranscriptionDeferrals.clear(context, info.id)
        true
    }

    /** The unique name [info] was enqueued under, with its members, among the names a request of this kind can have. */
    private fun uniqueWorkOf(context: Context, info: WorkInfo, kind: TranscriptionTags.Kind?, name: String): Pair<String, List<WorkInfo>>? {
        val own = if (kind == TranscriptionTags.Kind.AFTER_CALL) TranscriptionScheduler.AFTER_CALL_WORK_PREFIX else TranscriptionControl.TAP_WORK_PREFIX
        val parked = TranscriptionParking.keysFor(name).map { TranscriptionScheduler.PARKED_WORK_PREFIX + it }
        for (unique in listOf(own + name) + parked) {
            val members = TranscriptionWorkList.byUniqueName(context, unique) ?: return null
            if (members.any { it.id == info.id }) return unique to members
        }
        return null
    }
}

/** Runs one [TranscriptionKick.kick] off every hot path. Never retries: the next trigger, or the next app start, kicks again. */
class TranscriptionKickWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // An unknown reason resolves nothing: it never restarts anything (r2 H1).
        val reason = inputData.getString(TranscriptionKick.KEY_REASON)
            ?.let { r -> TranscriptionKick.Reason.entries.firstOrNull { it.name == r } }
            ?: return Result.success()
        if (inputData.getBoolean(TranscriptionKick.KEY_DELAYED, false)) TranscriptionKick.delayedKickStarted()
        val self = inputData.getString(TranscriptionKick.KEY_SELF)?.let { com.baba.callvault.utils.runCatchingSuspend { java.util.UUID.fromString(it) }.getOrNull() }
        com.baba.callvault.utils.runCatchingSuspend { TranscriptionKick.kick(applicationContext, reason, self) }
            .onFailure { AppLogger.w("CV:TranscriptionKick", "A kick failed: ${it.javaClass.simpleName}") }
        return Result.success()
    }
}
