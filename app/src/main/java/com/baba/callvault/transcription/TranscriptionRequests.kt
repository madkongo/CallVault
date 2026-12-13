/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.transcription.TranscriptionScheduler.TAG_PERIODIC
import com.baba.callvault.transcription.TranscriptionScheduler.TAG_RUN
import com.baba.callvault.transcription.TranscriptionScheduler.WORK_NAME
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.PromotedWork
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * Every WorkManager request of [TranscriptionWorker] is built here (BabApps #597, design r2 §2.2, commit 7a): the nightly sweep,
 * its retry, a tap or queue drain, an after-call run, a parked or held run and a kicked rebuild. Moved out of
 * [TranscriptionScheduler] unchanged, so the one file that builds a request with WorkManager constraints is the one that will
 * build its trigger instead.
 */
internal object TranscriptionRequests {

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

    /** The scheduler's own log tag: the lines these builders write read exactly as before the move. */
    private const val TAG = "CV:TranscriptionScheduler"
    private const val DAILY_PERIOD_HOURS = 24L
    private const val STATE_FILE = "cv_transcription_scheduler"
    private const val KEY_SIGNATURE = "signature"

    /**
     * The periodic sweep for [mode]: cancelled for a mode with no sweep, otherwise (re)scheduled daily at the configured HH:mm. See
     * [TranscriptionScheduler.apply], which also drops the after-call runs a mode change leaves waiting.
     */
    fun applySweep(context: Context, prefs: AppPreferences, mode: TranscriptionMode) {
        val workManager = WorkManager.getInstance(context)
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

    /** Unchanged -> KEEP; changed, or never recorded -> CANCEL_AND_REENQUEUE. Never UPDATE (see [applySweep]). */
    fun decide(oldSignature: String?, newSignature: String): ExistingPeriodicWorkPolicy =
        if (oldSignature == newSignature) ExistingPeriodicWorkPolicy.KEEP
        else ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE

    /** The schedule as one comparable string; digits are formatted with the root locale (see SyncScheduler C22). */
    fun signature(hour: Int, minute: Int, requiresCharging: Boolean, networkType: NetworkType): String =
        String.format(java.util.Locale.ROOT, "%02d:%02d", hour, minute) +
            "/charging=$requiresCharging/net=${networkType.name}"

    /**
     * A kicked request built again from its tags (G10 §3.9), under its own unique name, with REPLACE: the same inputs and
     * constraints (`requestSeq` carried, never re-read), and WorkManager's back-off starts again from nothing.
     */
    fun enqueueRebuilt(context: Context, uniqueName: String, tags: TranscriptionTags.Request) {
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

    fun oneTimeRequest(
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
            .enqueueUniqueWork(TranscriptionScheduler.SWEEP_RETRY_WORK_NAME, ExistingWorkPolicy.KEEP, request)
        AppLogger.i(TAG, "Sweep retry queued in $SWEEP_RETRY_DELAY_MINUTES min.")
    }

    /**
     * Queues [parked] under its own unique name (REPLACE unless [policy] says otherwise), under the current rules. [forceCharging]: a
     * Saver hold waits for a charger whatever the setting (G10-C §4.2: zero wakes until one).
     */
    fun enqueueParked(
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
        PromotedWork.enqueueUnique(WorkManager.getInstance(context), TranscriptionScheduler.PARKED_WORK_PREFIX + parked.key, policy, request)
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
