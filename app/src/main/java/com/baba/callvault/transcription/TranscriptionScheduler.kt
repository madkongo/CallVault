/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.utils.PromotedWork
import com.baba.callvault.data.settings.FrozenConsumer
import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.WorkManager
import com.baba.callvault.ProcessScope
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import com.baba.callvault.utils.safelog.templates.MiscLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Schedules (or cancels) the periodic [TranscriptionWorker] that transcribes everything not yet done.
 *
 * Idempotent: [apply] reconciles the current prefs with WorkManager using
 * KEEP or CANCEL_AND_REENQUEUE by a stored signature (never UPDATE, review C127), so it is safe to call from Settings, after boot, or whenever
 * a preference changes. Modelled directly on
 * [com.baba.callvault.system.storage.SyncScheduler] so there is one scheduling idiom in this app
 * rather than two.
 *
 * - MANUAL    -> no periodic work; only [runNow] transcribes anything.
 * - AUTOMATIC -> 24h period, first run at the next HH:mm.
 */
object TranscriptionScheduler {

    /** Unique WorkManager name for the periodic transcription sweep. */
    const val WORK_NAME = "cv_transcription_sweep"

    /** Unique name for a user-requested run, so repeated taps do not stack up duplicate work. */
    const val MANUAL_WORK_NAME = "cv_transcription_now"

    /** Unique-name prefix of an after-call run; the recording's display name follows (review C124). */
    const val AFTER_CALL_WORK_PREFIX = "cv_transcription_after_call:"

    /** Unique name for the one-time retry a periodic sweep asks for instead of returning retry (review N36). */
    const val SWEEP_RETRY_WORK_NAME = "cv_transcription_sweep_retry"

    /** Unique-name prefix of a run parked because mobile data is not allowed; its key follows (audit #16). */
    const val PARKED_WORK_PREFIX = "cv_transcription_parked:"

    /** On every transcription request, so a stop (and the pill) can reach all of them whatever their unique name. */
    const val TAG_RUN = "cv_transcription_run"

    /** On the periodic sweep only: [TranscriptionWorker] reads it to know it must never return retry (review N36). */
    const val TAG_PERIODIC = "cv_transcription_periodic"

    private const val TAG = "CV:TranscriptionScheduler"
    private const val WORK_QUERY_SECONDS = 5L

    /**
     * Reconciles the periodic sweep with the current prefs: cancels it for MANUAL, otherwise
     * (re)schedules a daily run anchored to the configured HH:mm.
     */
    fun apply(context: Context) {
        val prefs = AppPreferences(context)
        val mode = prefs.getTranscriptionMode()

        // Manual and per-call both mean "no sweep": per-call keeps up with new calls and deliberately
        // never touches the back catalogue.
        // A mode that no longer transcribes on call end drops the after-call runs still waiting (G10 §3.5, N2-116).
        // One at a time (r2 Kotlin L5): a cancel already running reads the list after this call anyway.
        if (!mode.transcribesOnCallEnd && afterCallCancel?.isActive != true) {
            afterCallCancel = ProcessScope.scope.launch { cancelQueuedAfterCallRuns(context.applicationContext) }
        }
        TranscriptionRequests.applySweep(context, prefs, mode)
    }

    /** Unchanged -> KEEP; changed, or never recorded -> CANCEL_AND_REENQUEUE. Never UPDATE (see [TranscriptionRequests.applySweep]). */
    internal fun decide(oldSignature: String?, newSignature: String): ExistingPeriodicWorkPolicy =
        TranscriptionRequests.decide(oldSignature, newSignature)

    /** The schedule as one comparable string (see [TranscriptionRequests.signature]). */
    internal fun signature(hour: Int, minute: Int, requiresCharging: Boolean, networkType: NetworkType): String =
        TranscriptionRequests.signature(hour, minute, requiresCharging, networkType)

    /**
     * Transcribes now, on request.
     *
     * Runs with **no constraints** on the phone (a cloud run still needs its network): the user asked
     * for this one and is presumably waiting, so making
     * them find a charger first would be obtuse. [displayName] names a single recording; null drains
     * the queue.
     *
     * [language] is a per-recording pick encoded by [TranscriptionLanguageChoice.encode], null meaning
     * "use the setting". It only reaches a named recording: a queue drain covers calls in whatever
     * languages happen to be waiting, and one answer could not be right for all of them.
     */
    fun runNow(
        context: Context,
        displayName: String? = null,
        requiresCharging: Boolean = false,
        language: String? = null,
        /**
         * The user started this from the app, after the confirmation dialog. Such a run posts no
         * "phone may get warm" notification unless it is long — see [TranscriptionNoticePolicy].
         */
        userRequested: Boolean = false,
        /** A per-run engine (#72 "transcribe again"); null uses the setting. Only reaches a named recording. */
        service: TranscriptionService? = null,
        /**
         * The delete-stamp sequence the request site read (G10 §2.7); null = absent = 0 for a named run, and "read it per
         * recording" for the queue drain. App code asks through [requestNow], which reads it; only tests pass none.
         */
        requestSeq: Long? = null,
        /** The site's read failed (r2 M5): the explicit UNREAD flag, never 0. */
        requestSeqUnread: Boolean = false,
        /** The call is only in Drive (G10 §7.5): the request waits for the Drive network rule and its run downloads the call. */
        driveOnly: Boolean = false,
    ) {
        supersedeParked(context, displayName)
        supersedeOldNames(context, displayName)
        val request = TranscriptionRequests.oneTimeRequest(
            context, displayName, requiresCharging, language, userRequested, service,
            kind = if (displayName == null) TranscriptionTags.Kind.SWEEP else TranscriptionTags.Kind.TAP,
            requestSeq = requestSeq,
            requestSeqUnread = requestSeqUnread,
            driveOnly = driveOnly && displayName != null,
        )

        // Each recording its own chain (G10 §3.1, #271): one tap's retry or failure never holds another recording's tap
        // back, and a recording's Stop cancels its own chain only. APPEND_OR_REPLACE keeps a second redo of the SAME
        // recording behind the first (C95). The queue drain keeps the old shared name, so it still cannot run twice.
        WorkManager.getInstance(context).enqueueUniqueWork(
            if (displayName == null) MANUAL_WORK_NAME else TranscriptionControl.TAP_WORK_PREFIX + displayName,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
        AppLogger.i(TAG, "Transcription requested (${displayName ?: "whole queue"}).")
    }

    /**
     * [runNow] as the app asks for it (G11-A2, #441; G10 §2.7, G11 R3-M1): the delete-stamp sequence is read NOW, when the run
     * is requested, off the main thread and immediately before the enqueue, and travels with the request. So a run requested
     * before a text delete stores nothing, however late it claims, and one requested after it is not affected.
     * - A named run (a tap, a retry, Transcribe again) carries the sequence, or the UNREAD flag when the read failed (the
     *   pre-check then does not run it and says "tap again").
     * - The queue drain ([displayName] null) carries the sequence it read; an unreadable read leaves it to read per recording
     *   when it reaches each one (the sweep rule), never a flag that would hold the whole drain.
     * Never called on the call-end path ([transcribeAfterCallIfEnabled] carries 0 and reads nothing).
     */
    suspend fun requestNow(
        context: Context,
        displayName: String? = null,
        requiresCharging: Boolean = false,
        language: String? = null,
        userRequested: Boolean = false,
        service: TranscriptionService? = null,
    ) {
        if (FreezeGate.heldForTap(context, FrozenConsumer.TRANSCRIPTION_RUN)) return
        val read = DeleteStamps.requestSeqNow(context)
        // A Boolean, so no recording name flows into the always-on line (AlwaysOnLogScanGuardTest derives forwarders from that).
        val isQueueDrain = displayName == null
        if (read.unread) {
            CallEndLog.record(
                context,
                SafeLine.of(if (isQueueDrain) LibraryLines.TRANSCRIPTION_REQUEST_DELETE_SEQ_UNREAD_PER_RECORDING else LibraryLines.TRANSCRIPTION_REQUEST_DELETE_SEQ_UNREAD_FLAGGED),
            )
        }
        val unreadNamed = read.unread && displayName != null
        runNow(
            context, displayName, requiresCharging, language, userRequested, service,
            requestSeq = if (read.unread) null else read.seq,
            requestSeqUnread = unreadNamed,
            driveOnly = displayName != null && isDriveOnlyNow(context, displayName),
        )
    }

    /**
     * Whether [displayName] is only in Drive right now. An unreadable catalog is "no" (UNKNOWN changes nothing): the request then
     * has no Drive network rule, and its run decides from the row it reads itself.
     */
    private suspend fun isDriveOnlyNow(context: Context, displayName: String): Boolean =
        RecordingCatalog.findResult(context, displayName).getOrNull()?.let { it.localUri == null && it.driveUri != null } == true

    /** A kicked request built again from its tags (G10 §3.9); see [TranscriptionRequests.enqueueRebuilt]. */
    internal fun enqueueRebuilt(context: Context, uniqueName: String, tags: TranscriptionTags.Request) =
        TranscriptionRequests.enqueueRebuilt(context, uniqueName, tags)

    /** The sweep's one-time retry (review N36); see [TranscriptionRequests.enqueueSweepRetry]. */
    fun enqueueSweepRetry(context: Context, onCharger: Boolean = false) = TranscriptionRequests.enqueueSweepRetry(context, onCharger)

    /**
     * The pill's Stop, "stop what runs" (G10 §3.1): the decoding runs and the queued taps, never another call's after-call run
     * that is waiting. See [TranscriptionStops.stopWhatRuns]. Returns how many stale rows were released.
     */
    suspend fun stopNow(context: Context): Int = TranscriptionStops.stopWhatRuns(context)

    /** A recording's Stop (G10 §3.1): only [displayName]'s runs and taps. See [TranscriptionStops.stopRecording]. */
    suspend fun stopNow(context: Context, displayName: String): Int = TranscriptionStops.stopRecording(context, displayName)

    /**
     * Transcribes [displayName] if the user asked for each call to be done as it ends.
     *
     * A no-op in every other mode, so the recording path can call it unconditionally and stays free of
     * transcription policy.
     *
     * Honours the charging preference as a **constraint rather than a veto**: a call can end anywhere,
     * and a 30-minute one costs about 30 minutes of all-core CPU, so it should wait for a charger — but
     * only waiting, never skipping. This mode schedules no sweep, so anything dropped here would never
     * be transcribed at all.
     */
    fun transcribeAfterCallIfEnabled(context: Context, displayName: String) {
        // Every mode (r2 L4): a run held for this call is due again now. Only an enqueue here; the query runs in the kick job.
        TranscriptionKick.request(context, TranscriptionKick.Reason.CALL_END)
        val prefs = AppPreferences(context)
        val mode = prefs.getTranscriptionMode()
        if (!mode.transcribesOnCallEnd) {
            // The silent branch of the pair. Queueing already says why it happened; not queueing said
            // nothing at all, so "my call was never transcribed" and "transcription is set to nightly"
            // produced identical logs.
            AppLogger.i(TAG, "Not queueing '$displayName': transcription mode is $mode, which does not run on call end")
            return
        }

        // Nothing can transcribe (no speech model, and no cloud engine): no run is queued, because it could only start, find that
        // out and end, once per call (BabApps #576). The call is held for the model instead, and the user is told once.
        if (nothingCanTranscribe(context, prefs)) {
            AppLogger.i(TAG, "Not queueing '$displayName': no speech model and no cloud engine; held for the model")
            holdForModel(context.applicationContext, displayName)
            return
        }

        queueAfterCall(context, displayName, prefs)
    }

    /** Queues the after-call run of [displayName] (KEEP: the same call queued twice is one run). */
    private fun queueAfterCall(context: Context, displayName: String, prefs: AppPreferences) {
        supersedeParked(context, displayName)
        val requiresCharging = prefs.getTranscriptionRequiresCharging()
        AppLogger.i(
            TAG,
            "Queueing $displayName: the call just ended" +
                if (requiresCharging) " (waits for a charger)" else ""
        )
        // Its own unique work, not the chain a tap uses: an after-call run waiting for a charger must never
        // be the prerequisite of a tapped Transcribe, and Stop must not silently drop it (review C124).
        // KEEP: the same call queued twice is one run. The worker defers to any run already going
        // ([TranscriptionRunGate]); a short exponential back-off keeps that wait short.
        val request = TranscriptionRequests.oneTimeRequest(context, displayName, requiresCharging, null, false, null, afterCall = true)
        WorkManager.getInstance(context).enqueueUniqueWork(
            AFTER_CALL_WORK_PREFIX + displayName,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    /**
     * True when a named run would wait for a speech model: an on-device run with no installed model, a prefs read and one file stat,
     * so it is safe on the call-end path. A cloud service is never "nothing" here: it needs no model, and whether its key is set up
     * is the run's own business (no key is decrypted and no client is built at call end).
     */
    internal val realNothingCanTranscribe: (Context, AppPreferences) -> Boolean = { context, prefs ->
        val model = com.baba.callvault.transcription.model.TranscriptionModel.fromId(prefs.getTranscriptionModelId())
            ?: com.baba.callvault.transcription.model.TranscriptionModel.DEFAULT
        !prefs.getTranscriptionService().isCloud &&
            com.baba.callvault.transcription.model.ModelRepository.pathFor(context, model) == null
    }

    /** Test seam for [realNothingCanTranscribe]: most tests queue after-call runs and need them queued, with or without a model on the JVM. */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var nothingCanTranscribe: (Context, AppPreferences) -> Boolean = realNothingCanTranscribe

    /**
     * The where-to-transcribe setting changed: re-applies the sweep (a cloud run needs a network) and asks the runs held for want of
     * an engine again (BabApps #576), since the engine may be the one just chosen.
     */
    fun serviceChanged(context: Context) {
        apply(context)
        TranscriptionKick.request(context, TranscriptionKick.Reason.MODEL_READY)
    }

    /** The hold for [nothingCanTranscribe], written off the call-end thread (a prefs commit); tests join it. */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var modelHoldJob: Job? = null

    private fun holdForModel(context: Context, displayName: String) {
        modelHoldJob = ProcessScope.scope.launch(Dispatchers.IO) {
            val parked = TranscriptionParking.Parked(displayName, null, false, null, afterCall = true)
            // The hold re-checks the engine itself (a model that landed before the record was written releases it at once). A hold
            // that could not be written must not lose the call: it is queued as a normal run, which holds itself again, or retries.
            if (!TranscriptionHolds.holdForMissingModel(context, parked, TranscriptionRunGate.Kind.AFTER_CALL)) {
                queueAfterCall(context, displayName, AppPreferences(context))
            }
        }
    }

    /** The last mode-change cancel [apply] started; tests join it. */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var afterCallCancel: Job? = null

    /**
     * A mode that no longer transcribes on call end (G10 §3.5): the after-call runs still WAITING are cancelled (a RUNNING
     * one finishes; the worker's own mode check drops one that starts later), and parked after-call runs are forgotten.
     * Blocking (one bounded WorkManager read). UNREAD cancels nothing here and leaves it to the run-time check.
     */
    internal fun cancelQueuedAfterCallRuns(context: Context): Int {
        if (AppPreferences(context).getTranscriptionMode().transcribesOnCallEnd) return 0
        val workManager = WorkManager.getInstance(context)
        val waiting = TranscriptionWorkList.byTag(context, TranscriptionTags.Kind.AFTER_CALL.tag)
            ?.filter { it.state == androidx.work.WorkInfo.State.ENQUEUED || it.state == androidx.work.WorkInfo.State.BLOCKED }
        if (waiting == null) AppLogger.w(TAG, "Mode change: the work list could not be read; each after-call run checks the mode itself")
        waiting?.forEach {
            // Asked again before each cancel: a switch back to "after each call" meanwhile keeps the runs it queued.
            if (AppPreferences(context).getTranscriptionMode().transcribesOnCallEnd) return 0
            PromotedWork.cancelWorkById(workManager, it.id)
            TranscriptionDeferrals.clear(context, it.id)
        }
        val parked = TranscriptionParking.all(context).filter { it.afterCall }
        parked.forEach {
            TranscriptionParking.clear(context, it.key)
            PromotedWork.cancelUniqueWork(workManager, PARKED_WORK_PREFIX + it.key)
            // The dropped run will not resume: its finished passes go (G10-C r1 L7).
            it.displayName?.let { name -> PassCheckpoint.deleteFor(context, listOf(name)) }
        }
        val cancelled = (waiting?.size ?: 0) + parked.size
        if (cancelled > 0) AppLogger.i(TAG, "Mode change: $cancelled waiting after-call run(s) cancelled")
        return cancelled
    }

    /**
     * Holds a run back until Wi-Fi (audit #16): it is remembered, and queued as one-time work whose network rule is the
     * current one, so it starts the moment an allowed network is there instead of on a back-off up to 5 h long. Replaces
     * an earlier parking of the same recording.
     */
    internal fun parkForMobileData(context: Context, parked: TranscriptionParking.Parked) {
        TranscriptionParking.park(context, parked)
        enqueueParked(context, parked)
        journal(context, SafeLine.of(LibraryLines.TRANSCRIPTION_CLOUD_RUN_PARKED))
    }

    private fun journal(context: Context, line: SafeLine) {
        AppLogger.i(TAG, line.render())
        com.baba.callvault.system.storage.DriveCopyJournal.record(context, SafeLine.of(LibraryLines.TRANSCRIPTION_PREFIXED, Arg.line(line)))
    }

    /**
     * A new tap for [displayName] replaces taps still queued under its OLD names (a rename since, §3.2): both resolve to this
     * recording, so leaving them would transcribe it twice (r2 Kotlin L6). The newest request is the user's latest choice.
     */
    private fun supersedeOldNames(context: Context, displayName: String?) {
        if (displayName == null) return
        val old = runCatching { RenameForwarding.withNamesForwardingTo(context, listOf(displayName)) - displayName }.getOrDefault(emptySet())
        old.forEach { PromotedWork.cancelUniqueWork(WorkManager.getInstance(context), TranscriptionControl.TAP_WORK_PREFIX + it) }
        if (old.isNotEmpty()) journal(context, SafeLine.of(LibraryLines.TRANSCRIPTION_TAP_REPLACED_OLDER_NAME))
    }

    /** A new request for [displayName] replaces its parked run: the same call must not be transcribed twice. */
    private fun supersedeParked(context: Context, displayName: String?) {
        val parked = TranscriptionParking.all(context).firstOrNull { it.displayName == displayName && displayName != null } ?: return
        TranscriptionParking.clear(context, parked.key)
        runCatching { PromotedWork.cancelUniqueWork(WorkManager.getInstance(context), PARKED_WORK_PREFIX + parked.key) }
        journal(context, SafeLine.of(LibraryLines.TRANSCRIPTION_PARKED_REPLACED))
    }

    /** Queues [parked] under its own unique name; see [TranscriptionRequests.enqueueParked]. */
    internal fun enqueueParked(
        context: Context,
        parked: TranscriptionParking.Parked,
        forceCharging: Boolean = false,
        policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE,
    ) = TranscriptionRequests.enqueueParked(context, parked, forceCharging, policy)

    /**
     * Queues every parked run again under the CURRENT network rule: with mobile data now allowed they no longer wait for
     * Wi-Fi (audit #16); with it off they keep waiting. One that is running this moment is left alone. Blocking (reads
     * WorkManager); returns how many were re-queued.
     */
    internal suspend fun releaseParkedNow(context: Context): Int {
        val workManager = WorkManager.getInstance(context)
        var requeued = 0
        // Only runs held for the network: a run held for a call, heat or Saver has its own release (G10-C, §4.2).
        TranscriptionParking.all(context).filter { it.holdReason == TranscriptionParking.HoldReason.MOBILE_DATA }.forEach { parked ->
            // The recording may have been deleted or merged away while the run waited: starting it would only fail.
            if (parked.displayName != null && RecordingCatalog.contains(context, parked.displayName) == false) {
                TranscriptionParking.clear(context, parked.key)
                runCatching { PromotedWork.cancelUniqueWork(workManager, PARKED_WORK_PREFIX + parked.key) }
                journal(context, SafeLine.of(LibraryLines.TRANSCRIPTION_PARKED_DROPPED_GONE))
                return@forEach
            }
            val states = runCatching {
                workManager.getWorkInfosForUniqueWork(PARKED_WORK_PREFIX + parked.key).get(WORK_QUERY_SECONDS, TimeUnit.SECONDS).map { it.state }
            }.getOrDefault(emptyList())
            if (androidx.work.WorkInfo.State.RUNNING in states) return@forEach
            enqueueParked(context, parked)
            requeued++
        }
        if (requeued > 0) journal(context, SafeLine.of(LibraryLines.TRANSCRIPTION_PARKED_REQUEUED, Arg.count(requeued)))
        return requeued
    }

    /**
     * A recording renamed outside the app: its parked and held runs (if any) now name the new file (C100), each keeping its
     * hold reason. Only work that exists while held (the network's and Saver's, with their constraint) is queued again; a
     * call or heat hold has no work until its release (G10-C, §4.2).
     */
    internal fun renameParked(context: Context, from: String, to: String) {
        // The same name: the record would be written under its own key and then cleared, which removes the hold (round 5, A8).
        if (from == to) return
        // Each record on its own: the new record is written FIRST and the old one cleared only once it is on disk, so a refused write loses no
        // held run; one record's failure is told and the loop goes on to the next (BabApps #576 round 4).
        TranscriptionParking.all(context).filter { it.displayName == from }.forEach { old ->
            runCatching {
                val moved = old.copy(displayName = to, storageKey = null)
                when (moved.holdReason) {
                    TranscriptionParking.HoldReason.MOBILE_DATA -> {
                        check(TranscriptionParking.park(context, moved)) { "the hold record was not committed" }
                        enqueueParked(context, moved)
                        journal(context, SafeLine.of(LibraryLines.TRANSCRIPTION_CLOUD_RUN_PARKED))
                    }
                    else -> TranscriptionHolds.rehold(context, moved)
                }
                val cleared = TranscriptionParking.clear(context, old.key)
                runCatching { PromotedWork.cancelUniqueWork(WorkManager.getInstance(context), PARKED_WORK_PREFIX + old.key) }
                // The old record is still on disk (its clear was refused and told): said as a rename that did not finish, not as a move.
                check(cleared) { "the old hold record was not removed" }
            }.onFailure {
                AppLogger.w(TAG, "A held run could not be moved to the new name: ${it.javaClass.simpleName}")
                CallEndLog.record(context, SafeLine.of(MiscLines.TRANSCRIPTION_PARKED_RENAME_FAILED, Arg.failure(it)))
            }
        }
    }

    /** [releaseParkedNow] on the IO dispatcher, for the settings switch. */
    suspend fun releaseParked(context: Context) {
        val app = context.applicationContext
        withContext(Dispatchers.IO) {
            runCatchingSuspend { releaseParkedNow(app) }
                .onFailure { AppLogger.w(TAG, "Could not re-queue the parked cloud runs: ${it.message}") }
        }
    }
}
