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
import android.os.BatteryManager
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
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
import java.util.Calendar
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

    /** Wait before the sweep's one-time retry; WorkManager's own backoff takes over if that run retries too. */
    private const val SWEEP_RETRY_DELAY_MINUTES = 15L

    /**
     * A tap's fallback back-off when a kick is missed (G10 §3.1). EXPONENTIAL since BabApps #576 (it was LINEAR, delay x attempt):
     * 30 s, 1, 2, 4 ... min, capped by WorkManager at 5 h. 📐 A tap that keeps being refused runs 10 times in its first 8.5 h
     * (cumulative 30 s x (2^n - 1)), then once per 5 h; LINEAR 30 s ran n(n+1)/4 min in: about 75 times a day, for ever.
     */
    private const val TAP_BACKOFF_SECONDS = 30L

    /**
     * Back-off of an after-call run that had to defer to another run, EXPONENTIAL since BabApps #576 (it was LINEAR 1 min, about 53
     * runs per waiting call on the first day): 1, 2, 4 ... min, capped by WorkManager at 5 h. 📐 Cumulative 2^n - 1 min, so 10 runs
     * in the first 17 h, then one per 5 h (about 5 a day). Only a PASSING cause retries now (a busy gate, a summary, a cloud
     * 429/5xx); a lasting one (no model, no cloud set-up, a metered network) is held until its own ready signal and never retries.
     */
    private const val AFTER_CALL_BACKOFF_MINUTES = 1L

    private const val TAG = "CV:TranscriptionScheduler"
    private const val WORK_QUERY_SECONDS = 5L
    private const val DAILY_PERIOD_HOURS = 24L
    private const val STATE_FILE = "cv_transcription_scheduler"
    private const val KEY_SIGNATURE = "signature"

    /**
     * Reconciles the periodic sweep with the current prefs: cancels it for MANUAL, otherwise
     * (re)schedules a daily run anchored to the configured HH:mm.
     */
    fun apply(context: Context) {
        val prefs = AppPreferences(context)
        val mode = prefs.getTranscriptionMode()
        val workManager = WorkManager.getInstance(context)

        // Manual and per-call both mean "no sweep": per-call keeps up with new calls and deliberately
        // never touches the back catalogue.
        // A mode that no longer transcribes on call end drops the after-call runs still waiting (G10 §3.5, N2-116).
        // One at a time (r2 Kotlin L5): a cancel already running reads the list after this call anyway.
        if (!mode.transcribesOnCallEnd && afterCallCancel?.isActive != true) {
            afterCallCancel = ProcessScope.scope.launch { cancelQueuedAfterCallRuns(context.applicationContext) }
        }
        if (!mode.needsPeriodicSweep) {
            PromotedWork.cancelUniqueWork(workManager, WORK_NAME)
            // Forgotten, so switching back on re-enqueues instead of KEEP-ing a request that no longer exists.
            context.applicationContext.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE)
                .edit().remove(KEY_SIGNATURE).apply()
            AppLogger.i(TAG, "Periodic transcription cancelled (mode=$mode).")
            return
        }

        val hour = prefs.getTranscriptionHour()
        val minute = prefs.getTranscriptionMinute()

        // Charging and battery-not-low by default: a backlog can be hours of sustained CPU, which is
        // not something to spend someone's battery on while they are out with the phone in a pocket.
        // A cloud service (issue #48) also needs a network: Wi-Fi unless mobile data was allowed.
        val run = runConstraints(prefs, requiresCharging = prefs.getTranscriptionRequiresCharging())
        val constraints = Constraints.Builder()
            .setRequiresCharging(run.requiresCharging)
            .setRequiredNetworkType(run.networkType)
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .build()

        val request = PeriodicWorkRequestBuilder<TranscriptionWorker>(
            DAILY_PERIOD_HOURS, TimeUnit.HOURS
        )
            .setConstraints(constraints)
            .setInitialDelay(nextDailyDelayMillis(hour, minute), TimeUnit.MILLISECONDS)
            .addTag(TAG_RUN)
            .addTag(TAG_PERIODIC)
            .addTag(TranscriptionTags.Kind.SWEEP.tag)
            .build()

        // UPDATE is not used: it keeps the queued request's own timing, so a new hour was ignored once the
        // sweep had run (review C127). An unchanged schedule is KEEP (a live request is left alone, and one is
        // enqueued when none is live); a changed one is a fresh request with a delay counted from now.
        // Everything that changes WHEN or WHETHER the sweep runs is in the signature, because KEEP no longer
        // carries a changed constraint across the way UPDATE did.
        val state = context.applicationContext.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE)
        val signature = signature(hour, minute, run.requiresCharging, run.networkType)
        val policy = decide(state.getString(KEY_SIGNATURE, null), signature)
        PromotedWork.enqueueUniquePeriodic(workManager, WORK_NAME, policy, request)
        state.edit().putString(KEY_SIGNATURE, signature).apply()
        AppLogger.i(TAG, "Periodic transcription ${policy.name} at $hour:$minute ($signature).")
    }

    /** Unchanged -> KEEP; changed, or never recorded -> CANCEL_AND_REENQUEUE. Never UPDATE (see [apply]). */
    internal fun decide(oldSignature: String?, newSignature: String): ExistingPeriodicWorkPolicy =
        if (oldSignature == newSignature) ExistingPeriodicWorkPolicy.KEEP
        else ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE

    /** The schedule as one comparable string; digits are formatted with the root locale (see SyncScheduler C22). */
    internal fun signature(hour: Int, minute: Int, requiresCharging: Boolean, networkType: NetworkType): String =
        String.format(java.util.Locale.ROOT, "%02d:%02d", hour, minute) +
            "/charging=$requiresCharging/net=${networkType.name}"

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
        val request = oneTimeRequest(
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

    /**
     * A kicked request built again from its tags (G10 §3.9), under its own unique name, with REPLACE: the same inputs and
     * constraints (`requestSeq` carried, never re-read), and WorkManager's back-off starts again from nothing.
     */
    internal fun enqueueRebuilt(context: Context, uniqueName: String, tags: TranscriptionTags.Request) {
        val afterCall = tags.kind == TranscriptionTags.Kind.AFTER_CALL
        val request = oneTimeRequest(
            context,
            tags.name,
            requiresCharging = afterCall && AppPreferences(context).getTranscriptionRequiresCharging(),
            language = tags.language,
            userRequested = tags.userRequested,
            service = tags.service?.let { TranscriptionService.fromKey(it) },
            afterCall = afterCall,
            kind = tags.kind,
            requestSeq = tags.requestSeq,
            requestSeqUnread = tags.requestSeqUnread,
            driveOnly = tags.driveOnly,
        )
        PromotedWork.enqueueUnique(WorkManager.getInstance(context), uniqueName, ExistingWorkPolicy.REPLACE, request)
    }

    private fun oneTimeRequest(
        context: Context,
        displayName: String?,
        requiresCharging: Boolean,
        language: String?,
        userRequested: Boolean,
        service: TranscriptionService?,
        afterCall: Boolean = false,
        kind: TranscriptionTags.Kind? = if (afterCall) TranscriptionTags.Kind.AFTER_CALL else TranscriptionTags.Kind.TAP,
        requestSeq: Long? = null,
        requestSeqUnread: Boolean = false,
        driveOnly: Boolean = false,
    ): androidx.work.OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<TranscriptionWorker>()
            .apply {
                // The queue drain names no recording, but carries the sequence it was requested with (G11-A2).
                if (displayName == null && requestSeq != null) setInputData(workDataOf(TranscriptionWorker.KEY_REQUEST_SEQ to requestSeq))
                if (displayName != null) {
                    setInputData(
                        workDataOf(
                            TranscriptionWorker.KEY_DISPLAY_NAME to displayName,
                            // Absent unless the user picked one, which is what lets the worker tell
                            // "chose auto-detect" apart from "did not choose".
                            TranscriptionWorker.KEY_LANGUAGE to language,
                            TranscriptionWorker.KEY_USER_REQUESTED to userRequested,
                            TranscriptionWorker.KEY_SERVICE to service?.key,
                            // Only an after-call run is subject to the one-SIM rule (issue #81), checked by the worker.
                            TranscriptionWorker.KEY_AFTER_CALL to afterCall,
                            TranscriptionWorker.KEY_REQUEST_SEQ to requestSeq,
                            TranscriptionWorker.KEY_REQUEST_SEQ_UNREAD to requestSeqUnread,
                        )
                    )
                }
                // A cloud run waits for its network even when tapped: Wi-Fi only means Wi-Fi only.
                val run = runConstraints(AppPreferences(context), requiresCharging, service, driveOnly)
                setConstraints(
                    Constraints.Builder()
                        .setRequiresCharging(run.requiresCharging)
                        .setRequiredNetworkType(run.networkType)
                        // An unattended after-call run does not start on a nearly flat battery (review R10); the
                        // nightly sweep already had this. A tap is the user's own decision and is never held.
                        .setRequiresBatteryNotLow(afterCall)
                        .build()
                )
                addTag(TAG_RUN)
                // What later readers need and WorkManager never shows again: kind, recording and inputs (G10 §3.1).
                TranscriptionTags.tagsFor(
                    TranscriptionTags.Request(
                        kind = kind,
                        name = displayName,
                        language = language.takeIf { displayName != null },
                        service = service?.key.takeIf { displayName != null },
                        userRequested = userRequested && displayName != null,
                        requestSeq = requestSeq,
                        requestSeqUnread = requestSeqUnread && displayName != null,
                        driveOnly = driveOnly && displayName != null,
                    )
                ).forEach(::addTag)
                // A tap's back-off is only the fallback when a kick is missed (§3.1, §3.9).
                if (displayName != null && !afterCall) setBackoffCriteria(BackoffPolicy.EXPONENTIAL, TAP_BACKOFF_SECONDS, TimeUnit.SECONDS)
                if (afterCall) setBackoffCriteria(BackoffPolicy.EXPONENTIAL, AFTER_CALL_BACKOFF_MINUTES, TimeUnit.MINUTES)
            }
            .build()

    /**
     * The sweep's retry, as one-time work. A periodic worker that returns retry runs on WorkManager's
     * backoff (up to 5 h), not on its period, so a bad night could push the next run far off the chosen time
     * (review N36). The periodic work succeeds instead and asks for this: the same drain, a little later,
     * under the sweep's own constraints. KEEP, so two bad nights in a row do not stack up retries.
     *
     * [onCharger] (a Saver hold, G10-C §4.2): its own unique name [TranscriptionHolds.SWEEP_RETRY_CHARGER_WORK_NAME], with
     * REPLACE and a charger required, so a plain retry an earlier call hold left is never kept in its place.
     */
    fun enqueueSweepRetry(context: Context, onCharger: Boolean = false) {
        val prefs = AppPreferences(context)
        val run = runConstraints(prefs, requiresCharging = onCharger || prefs.getTranscriptionRequiresCharging())
        val request = OneTimeWorkRequestBuilder<TranscriptionWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiresCharging(run.requiresCharging)
                    .setRequiredNetworkType(run.networkType)
                    .setRequiresBatteryNotLow(true)
                    .setRequiresStorageNotLow(true)
                    .build()
            )
            .setInitialDelay(SWEEP_RETRY_DELAY_MINUTES, TimeUnit.MINUTES)
            .addTag(TAG_RUN)
            .addTag(TranscriptionTags.Kind.SWEEP.tag)
            .addTag(TranscriptionTags.SWEEP_RETRY)
            .build()
        if (onCharger) {
            PromotedWork.enqueueUnique(WorkManager.getInstance(context), TranscriptionHolds.SWEEP_RETRY_CHARGER_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
            AppLogger.i(TAG, "Sweep retry queued for the next charger (Battery Saver is on).")
            return
        }
        WorkManager.getInstance(context)
            .enqueueUniqueWork(SWEEP_RETRY_WORK_NAME, ExistingWorkPolicy.KEEP, request)
        AppLogger.i(TAG, "Sweep retry queued in $SWEEP_RETRY_DELAY_MINUTES min.")
    }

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
        val request = oneTimeRequest(context, displayName, requiresCharging, null, false, null, afterCall = true)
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

    /**
     * Queues [parked] under its own unique name (REPLACE unless [policy] says otherwise), under the current rules. [forceCharging]: a
     * Saver hold waits for a charger whatever the setting (G10-C §4.2: zero wakes until one).
     */
    internal fun enqueueParked(
        context: Context,
        parked: TranscriptionParking.Parked,
        forceCharging: Boolean = false,
        policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE,
    ) {
        val prefs = AppPreferences(context)
        val request = oneTimeRequest(
            context,
            parked.displayName,
            requiresCharging = forceCharging || (parked.afterCall && prefs.getTranscriptionRequiresCharging()),
            language = parked.language,
            userRequested = parked.userRequested,
            service = parked.service?.let { TranscriptionService.fromKey(it) },
            afterCall = parked.afterCall,
            // Carried, never re-read (G10 §2.7): a parked request keeps the sequence it was requested with.
            requestSeq = parked.requestSeq,
            requestSeqUnread = parked.requestSeqUnread,
            kind = when {
                parked.displayName == null -> TranscriptionTags.Kind.SWEEP
                parked.afterCall -> TranscriptionTags.Kind.AFTER_CALL
                else -> TranscriptionTags.Kind.TAP
            },
            driveOnly = parked.driveOnly && parked.displayName != null,
        )
        PromotedWork.enqueueUnique(WorkManager.getInstance(context), PARKED_WORK_PREFIX + parked.key, policy, request)
    }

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

    /** The constraints for one run under the current where-to-transcribe settings. */
    private fun runConstraints(
        prefs: AppPreferences,
        requiresCharging: Boolean,
        service: TranscriptionService? = null,
        driveOnly: Boolean = false,
    ): TranscriptionRouting.RunConstraints =
        TranscriptionRouting.constraints(
            isCloud = (service ?: prefs.getTranscriptionService()).isCloud,
            allowMobileData = prefs.getTranscriptionCloudMobileData(),
            requiresCharging = requiresCharging,
            driveOnly = if (driveOnly) TranscriptionRouting.driveNetwork(prefs.isDriveWifiOnly()) else null,
        )

    /** Millis from now until the next occurrence of [hour]:[minute] (today if ahead, else tomorrow). */
    private fun nextDailyDelayMillis(hour: Int, minute: Int): Long {
        val now = System.currentTimeMillis()
        val next = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (next.timeInMillis <= now) next.add(Calendar.DAY_OF_YEAR, 1)
        return next.timeInMillis - now
    }
}
