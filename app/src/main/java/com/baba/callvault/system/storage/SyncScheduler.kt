/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import com.baba.callvault.utils.PromotedWork
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch

/**
 * Schedules (or cancels) the periodic [SyncSweepWorker] that copies recordings to the Drive folder on a
 * cadence. Idempotent: [apply] reconciles the current prefs with WorkManager without disturbing a live request
 * whose schedule did not change (KEEP; never UPDATE), so it is safe to call repeatedly (e.g. from the wizard, settings, or after boot).
 *
 * - LOCAL target or IMMEDIATE schedule -> no periodic work (per-recording copy handled by [StorageRouter]).
 * - DAILY  -> 24h period, first run at the next HH:mm.
 * - WEEKLY -> 7-day period, first run at the next dayOfWeek@HH:mm.
 */
object SyncScheduler {

    /** Unique WorkManager name for the periodic cloud sweep. */
    const val WORK_NAME = "cv_sync_sweep"

    private const val TAG = "CV:SyncScheduler"
    private const val STATE_FILE = "cv_sync_scheduler"
    private const val KEY_SIGNATURE = "signature"
    private const val DAILY_PERIOD_HOURS = 24L
    private const val WEEKLY_PERIOD_DAYS = 7L
    private const val DAYS_PER_WEEK = 7

    /**
     * Reconciles the periodic sweep with the current prefs. Cancels it for LOCAL/IMMEDIATE; otherwise
     * (re)schedules a DAILY or WEEKLY [SyncSweepWorker] anchored to the configured HH:mm (and day).
     */
    fun apply(context: Context) {
        // The Immediate-mode catch-up follows the same target and schedule (G16 §4.4).
        runCatching { DriveCatchUpWorker.apply(context) }.onFailure { AppLogger.w(TAG, "Catch-up schedule failed: ${it.javaClass.simpleName}") }
        // The Wi-Fi-only stale notice (G16 §4.1), off the main thread: it reads the catalog.
        com.baba.callvault.ProcessScope.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            com.baba.callvault.utils.runCatchingSuspend { DriveWifiWait.check(context.applicationContext) }
        }
        // Row 93 (#528): a catalog seed still queued under the old network constraint stops waiting once the setting needs none
        // (device-only, or the Drive folder removed). Every change of target or Drive folder, and the folder-paused card, ends here.
        com.baba.callvault.ProcessScope.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            com.baba.callvault.data.recordings.CatalogSeedWorker.releaseNetworkWaitIfNone(context.applicationContext)
        }
        val prefs = AppPreferences(context)
        val target = prefs.getStorageTarget()
        val mode = prefs.getSyncScheduleMode()
        val workManager = WorkManager.getInstance(context)

        val scheduler = context.applicationContext.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE)
        val oldSignature = scheduler.getString(KEY_SIGNATURE, null)

        if (target == StorageTarget.LOCAL || mode == SyncScheduleMode.IMMEDIATE) {
            PromotedWork.cancelUniqueWork(workManager, WORK_NAME)
            scheduler.edit().remove(KEY_SIGNATURE).apply()
            AppLogger.i(TAG, "Periodic sweep cancelled (target=$target mode=$mode).")
            val was = if (oldSignature == null) DriveLogArgs.word(DriveLines.W_NONE_WORD) else signatureArg(oldSignature)
            DriveCopyJournal.record(context, SafeLine.of(DriveLines.SCHED_CANCELLED, Arg.code(target), Arg.code(mode), was))
            // Only when Drive sync is really off. IMMEDIATE still copies to Drive after each call, and apply() runs at
            // every app start, so a notice about a still-active backup must stay (review N7).
            if (target == StorageTarget.LOCAL) DriveBackupNotice.onDriveSyncOff(context, SafeLine.of(DriveLines.SYNC_OFF_TARGET, Arg.code(target)))
            return
        }

        val hour = prefs.getSyncTimeHour()
        val minute = prefs.getSyncTimeMinute()
        // T6 (G16 §4.1): not roaming, or unmetered while "Drive only on unmetered Wi-Fi" is on; the rule is in the signature.
        val constraints = DriveNetworkRule.sweepConstraints(context)

        val dayOfWeek = prefs.getSyncDayOfWeek()
        val initialDelayMillis = initialDelayMillis(mode, hour, minute, dayOfWeek)
        val request = buildRequest(mode, initialDelayMillis, constraints)

        // UPDATE is never used: it keeps the old request's enqueue time and run count, so a plain re-application
        // (app start, call end, settings screen) added a fresh delay to the OLD enqueue time and the sweep ran
        // minutes early or a day late (BabApps item 138), and after failed runs the backoff overrode a new time
        // (drive1). An unchanged schedule is KEEP: WorkManager leaves a live request alone and enqueues this one
        // when none is live (none, cancelled, failed). A changed schedule is a fresh request with a delay from now.
        //
        // Nothing here reads WorkManager's state first: apply() runs on the main thread (app start, Settings, the
        // end of a call), and that read waited up to 3 s behind WorkManager's own queue (review C25) without
        // changing what WorkManager does. Which of the two happened is read back off this thread, for the journal.
        val signature = signature(target, mode, hour, minute, dayOfWeek, DriveNetworkRule.signature(context))
        val decision = decide(oldSignature, signature)
        val operation = PromotedWork.enqueueUniquePeriodic(workManager, WORK_NAME, decision.policy, request)
        scheduler.edit().putString(KEY_SIGNATURE, signature).apply()
        AppLogger.i(TAG, "Periodic sweep ${decision.policy.name} (mode=$mode at $hour:$minute, initialDelayMs=$initialDelayMillis).")
        logOutcome(context, workManager, operation, request.id, decision, oldSignature, signature, initialDelayMillis / 60_000, Reanchor(mode, hour, minute, dayOfWeek, constraints))
    }


    /** Millis until the next run of [mode] at [hour]:[minute] (and [dayOfWeek] when weekly). */
    private fun initialDelayMillis(mode: SyncScheduleMode, hour: Int, minute: Int, dayOfWeek: Int): Long = when (mode) {
        SyncScheduleMode.DAILY -> nextDailyDelayMillis(hour, minute)
        SyncScheduleMode.WEEKLY -> nextWeeklyDelayMillis(dayOfWeek, hour, minute)
        SyncScheduleMode.IMMEDIATE -> 0L // never scheduled (handled in apply)
    }

    /**
     * The periodic request. A short, linear retry delay instead of WorkManager's default (exponential up to 5 hours): see
     * [CloudCopyPolicy.SWEEP_BACKOFF_MINUTES].
     */
    private fun buildRequest(mode: SyncScheduleMode, initialDelayMillis: Long, constraints: Constraints): PeriodicWorkRequest {
        val (repeatInterval, repeatUnit) =
            if (mode == SyncScheduleMode.WEEKLY) WEEKLY_PERIOD_DAYS to TimeUnit.DAYS else DAILY_PERIOD_HOURS to TimeUnit.HOURS
        return PeriodicWorkRequestBuilder<SyncSweepWorker>(repeatInterval, repeatUnit)
            .setConstraints(constraints)
            .setInitialDelay(initialDelayMillis, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.LINEAR, CloudCopyPolicy.SWEEP_BACKOFF_MINUTES, TimeUnit.MINUTES)
            .build()
    }

    /** What the drift re-anchor needs to build the same request again. */
    private data class Reanchor(
        val mode: SyncScheduleMode, val hour: Int, val minute: Int, val dayOfWeek: Int, val constraints: Constraints,
    )

    /** How far WorkManager's next run may sit from the chosen HH:mm before it is put back (review C152). */
    internal const val DRIFT_TOLERANCE_MS = PeriodicReanchor.DRIFT_TOLERANCE_MS

    /**
     * Review C152: WorkManager dates each next period from the END of the previous run, so "daily at HH:mm" drifts
     * later (start latency, run time, retries) and shifts at DST. True only when the stored request is a plain waiting
     * one: ENQUEUED, no retry pending ([runAttemptCount] 0), its next run still ahead of [nowMillis] (a run that is due
     * but waiting for the network is never pushed out), and further than [DRIFT_TOLERANCE_MS] from [anchorMillis].
     * The re-anchored run lands exactly on the anchor, never before it (the 'ran minutes early' bug, item 138).
     */
    internal fun needsReanchor(
        state: WorkInfo.State, runAttemptCount: Int, nextScheduleMillis: Long, anchorMillis: Long, nowMillis: Long,
    ): Boolean = PeriodicReanchor.needsReanchor(state, runAttemptCount, nextScheduleMillis, anchorMillis, nowMillis)

    /** What [apply] does with the stored request: the WorkManager policy and why. */
    internal data class Decision(val policy: ExistingPeriodicWorkPolicy, val reason: Reason)

    internal enum class Reason { UNCHANGED, CHANGED }

    /**
     * Unchanged signature -> KEEP (WorkManager keeps a live request, and enqueues the new one when nothing live
     * holds the name). Changed signature -> CANCEL_AND_REENQUEUE. Never UPDATE (see [apply]).
     */
    internal fun decide(oldSignature: String?, newSignature: String): Decision =
        if (oldSignature?.let(::latinDigits) != latinDigits(newSignature)) {
            Decision(ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, Reason.CHANGED)
        } else {
            Decision(ExistingPeriodicWorkPolicy.KEEP, Reason.UNCHANGED)
        }

    /**
     * The always-on journal wording for a [Decision], once WorkManager has stored it. [enqueuedNow] is whether the
     * unique work now holds the request [apply] just built (null: it could not be read back, see [readBackFailure]);
     * [nextMin] is WorkManager's own next run for the request it holds, when known.
     */
    internal fun describe(
        decision: Decision,
        old: String?,
        new: String,
        firstRunMin: Long,
        enqueuedNow: Boolean?,
        nextMin: Long?,
        readBackFailure: Throwable? = null,
    ): SafeLine = when {
        decision.reason == Reason.CHANGED ->
            SafeLine.of(
                DriveLines.SCHED_CHANGED, old?.let { signatureArg(it) } ?: DriveLogArgs.word(DriveLines.W_NONE_WORD), signatureArg(new),
                Arg.count(firstRunMin.toInt()),
            )
        enqueuedNow == true -> SafeLine.of(DriveLines.SCHED_UNCHANGED_REENQUEUED, signatureArg(new), Arg.count(firstRunMin.toInt()))
        enqueuedNow == false ->
            SafeLine.of(DriveLines.SCHED_KEEP, nextMin?.let { Arg.count(it.toInt()) } ?: DriveLogArgs.word(DriveLines.W_UNKNOWN), signatureArg(new))
        else ->
            SafeLine.of(DriveLines.SCHED_KEEP_ASKED, signatureArg(new), readBackFailure?.let { Arg.failure(it) } ?: DriveLogArgs.word(DriveLines.W_NO_REASON))
    }

    private val SIGNATURE_SHAPE = Regex("""([A-Z_]{1,20})/([A-Z_]{1,20})/(\d)(\d):(\d)(\d)(?:/day(\d))?/(net-connected|net-unmetered)""")

    /**
     * A schedule signature ([signature]) in a journal line, byte for byte: its mode and target as the enums they name, its
     * zero-padded time as four digits, its weekday, and its network rule as one of the two words. A stored signature of any
     * other shape prints `<signature>` (it can come from an older version; it is never copied through as text).
     */
    internal fun signatureArg(signature: String): Arg {
        val m = SIGNATURE_SHAPE.matchEntire(signature) ?: return DriveLogArgs.word(DriveLines.W_SIGNATURE_OTHER)
        val mode = SyncScheduleMode.entries.firstOrNull { it.name == m.groupValues[1] }
        val target = StorageTarget.entries.firstOrNull { it.name == m.groupValues[2] }
        if (mode == null || target == null) return DriveLogArgs.word(DriveLines.W_SIGNATURE_OTHER)
        val digit = { i: Int -> Arg.count(m.groupValues[i].single() - '0') }
        val day = m.groupValues[7].takeIf { it.isNotEmpty() }?.let { Arg.line(SafeLine.of(DriveLines.SIGNATURE_DAY, Arg.count(it.single() - '0'))) }
            ?: DriveLogArgs.word(DriveLines.W_EMPTY)
        val network = DriveLogArgs.word(if (m.groupValues[8] == "net-unmetered") DriveLines.W_NET_UNMETERED else DriveLines.W_NET_CONNECTED)
        return Arg.line(SafeLine.of(DriveLines.SIGNATURE, Arg.code(mode), Arg.code(target), digit(3), digit(4), digit(5), digit(6), day, network))
    }

    private const val READ_BACK_TIMEOUT_SECONDS = 10L

    /**
     * The schedule as one comparable string; only what changes WHEN or WHETHER the sweep runs.
     *
     * Formatted with [Locale.ROOT]: the default locale's `format` writes Persian, Bengali or Arabic digits,
     * so a signature stored under one language never matched one built under another and every app start
     * cancelled and re-enqueued the sweep (review C22).
     */
    internal fun signature(target: StorageTarget, mode: SyncScheduleMode, hour: Int, minute: Int, dayOfWeek: Int, network: String = "net-connected"): String =
        "$mode/$target/" + String.format(Locale.ROOT, "%02d:%02d", hour, minute) +
            (if (mode == SyncScheduleMode.WEEKLY) "/day$dayOfWeek" else "") + "/$network"

    /**
     * [s] with every decimal digit, of any script, turned into its Latin form. A signature stored before the
     * C22 fix may hold native digits; read through this it compares equal to the same schedule now.
     */
    internal fun latinDigits(s: String): String = buildString(s.length) {
        for (c in s) {
            val d = Character.digit(c, 10)
            append(if (d >= 0) '0' + d else c)
        }
    }

    /**
     * Writes, off the caller's thread, what the enqueue did (from whether the unique work now holds [requestId])
     * and what WorkManager itself reports: state, attempt count and the next run time. Every wait has a time
     * limit, and a failure to read is a journal line with its reason.
     */
    private fun logOutcome(
        context: Context,
        workManager: WorkManager,
        operation: androidx.work.Operation,
        requestId: java.util.UUID,
        decision: Decision,
        old: String?,
        new: String,
        firstRunMin: Long,
        reanchor: Reanchor,
    ) {
        Thread({
            val lines = runCatching {
                operation.result.get(READ_BACK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                val infos = workManager.getWorkInfosForUniqueWork(WORK_NAME).get(READ_BACK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                val enqueuedNow = infos.any { it.id == requestId }
                val nextMin = infos.firstOrNull { it.nextScheduleTimeMillis != Long.MAX_VALUE }
                    ?.let { (it.nextScheduleTimeMillis - System.currentTimeMillis()) / 60_000 }
                val state = if (infos.isEmpty()) SafeLine.of(DriveLines.SCHED_NO_REQUEST)
                else SafeLine.of(
                    DriveLines.ARG_ONLY,
                    Arg.list(
                        infos.map {
                            val next = it.nextScheduleTimeMillis
                            Arg.line(
                                SafeLine.of(
                                    DriveLines.SCHED_REPORTS, DriveLogArgs.word(workStateWord(it.state)), Arg.count(it.runAttemptCount),
                                    if (next == Long.MAX_VALUE) DriveLogArgs.word(DriveLines.W_NOT_AVAILABLE)
                                    else Arg.line(SafeLine.of(DriveLines.SCHED_NEXT_MIN, Arg.count(((next - System.currentTimeMillis()) / 60_000).toInt()))),
                                ),
                            )
                        },
                        ListSep.SEMICOLON,
                    ),
                )
                val moved = if (decision.reason == Reason.UNCHANGED && infos.size == 1 && enqueuedNow == false) reanchorIfDrifted(workManager, infos.single(), reanchor) else null
                listOfNotNull(describe(decision, old, new, firstRunMin, enqueuedNow, nextMin), state, moved)
            }.getOrElse {
                AppLogger.w(TAG, "Could not read the sweep request back from WorkManager: ${it.javaClass.simpleName}: ${it.message}")
                listOf(describe(decision, old, new, firstRunMin, null, null, it))
            }
            lines.forEachIndexed { i, line ->
                val journalLine: SafeLine = if (i == 0) SafeLine.of(DriveLines.SCHED_FIRST_LINE, Arg.line(line), Arg.count(CloudCopyPolicy.SWEEP_BACKOFF_MINUTES.toInt())) else line
                DriveCopyJournal.record(context, journalLine)
            }
        }, "cv-sync-sched-log").start()
    }

    /**
     * Off the main thread, from [logOutcome]: puts a drifted waiting request back on the chosen time. Returns the journal
     * line, or null when nothing was drifted.
     */
    private fun reanchorIfDrifted(workManager: WorkManager, info: WorkInfo, r: Reanchor): SafeLine? =
        PeriodicReanchor.reanchor(
            workManager, info, WORK_NAME, initialDelayMillis(r.mode, r.hour, r.minute, r.dayOfWeek),
        ) { delay -> buildRequest(r.mode, delay, r.constraints) }?.let {
            SafeLine.of(DriveLines.SCHED_REANCHORED, Arg.count(it.driftMin.toInt()), Arg.count(it.nextInMin.toInt()))
        }

    private fun workStateWord(state: WorkInfo.State): DriveLines = when (state) {
        WorkInfo.State.ENQUEUED -> DriveLines.W_STATE_ENQUEUED
        WorkInfo.State.RUNNING -> DriveLines.W_STATE_RUNNING
        WorkInfo.State.SUCCEEDED -> DriveLines.W_STATE_SUCCEEDED
        WorkInfo.State.FAILED -> DriveLines.W_STATE_FAILED
        WorkInfo.State.BLOCKED -> DriveLines.W_STATE_BLOCKED
        WorkInfo.State.CANCELLED -> DriveLines.W_STATE_CANCELLED
    }

    /** Millis from now until the next occurrence of [hour]:[minute] (today if still ahead, else tomorrow). */
    private fun nextDailyDelayMillis(hour: Int, minute: Int): Long {
        val now = System.currentTimeMillis()
        val next = atTime(hour, minute)
        if (next.timeInMillis <= now) next.add(Calendar.DAY_OF_YEAR, 1)
        return next.timeInMillis - now
    }

    /**
     * Millis from now until the next occurrence of [dayOfWeek] at [hour]:[minute].
     * [dayOfWeek] uses [java.util.Calendar] constants (SUNDAY=1..SATURDAY=7).
     */
    private fun nextWeeklyDelayMillis(dayOfWeek: Int, hour: Int, minute: Int): Long {
        val now = System.currentTimeMillis()
        val next = atTime(hour, minute)
        // Days until the target weekday (0..6), normalised into the week.
        var dayDelta = (dayOfWeek - next.get(Calendar.DAY_OF_WEEK) + DAYS_PER_WEEK) % DAYS_PER_WEEK
        next.add(Calendar.DAY_OF_YEAR, dayDelta)
        if (next.timeInMillis <= now) next.add(Calendar.DAY_OF_YEAR, DAYS_PER_WEEK)
        return next.timeInMillis - now
    }

    /** A [Calendar] set to today at [hour]:[minute] with seconds/millis cleared. */
    private fun atTime(hour: Int, minute: Int): Calendar = Calendar.getInstance().apply {
        timeInMillis = System.currentTimeMillis()
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
}
