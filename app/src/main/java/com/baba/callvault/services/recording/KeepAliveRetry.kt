/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.services.recording

import android.content.Context
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import java.util.concurrent.TimeUnit

/**
 * Review R3: when Android refuses the keep-alive's foreground start, or the service gives up because its own
 * startForeground failed, nothing used to try again, so recording, the watchdog and app-call detection stayed off until
 * something else happened to start the app. This queues a few one-shot retries through WorkManager, which the system
 * holds even when the process is gone.
 *
 * Bounded ([MAX_ATTEMPTS], [RETRY_DELAY_MS] apart) so a phone that always refuses is retried a handful of times, not
 * for ever. It only ever adds a start attempt after a refusal: the normal start is untouched. Every step is written to
 * the always-on log.
 */
object KeepAliveRetry {

    private const val TAG = "CV:KeepAliveRetry"
    private const val WORK_NAME = "keep-alive-retry"
    internal const val KEY_ATTEMPT = "attempt"
    internal const val KEY_QUEUED_AT = "queued_at_ms"

    /** The delay this retry was really queued with (BabApps #423): the late note subtracts it, not [RETRY_DELAY_MS]. */
    internal const val KEY_DELAY_MS = "delay_ms"

    /** A retry that runs this much later than planned was deferred by the system (app standby, Doze): worth a line. */
    private const val LATE_AFTER_MS = 2 * 60_000L

    const val MAX_ATTEMPTS = 5
    const val RETRY_DELAY_MS = 3 * 60_000L

    fun delayForAttempt(attempt: Int): Long? = if (attempt in 1..MAX_ATTEMPTS) RETRY_DELAY_MS else null

    fun needsRetry(running: Boolean, userStopped: Boolean): Boolean = !running && !userStopped

    /**
     * The work policy of a queue request. A refusal seen from Application.onCreate must KEEP a chain that exists: each
     * retry's own process start runs onCreate, and REPLACE there reset the chain to attempt 1 for ever (a wake every
     * 3 minutes, review 2026-11-22). The chain's own worker and the other callers still REPLACE (attempt+1).
     */
    fun workPolicy(fromAppStart: Boolean): ExistingWorkPolicy = if (fromAppStart) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE

    /** Queues retry number [attempt] (1-based); replaces one already queued, except from app start ([fromAppStart]: keeps it). */
    @LegacyAlwaysOnLine
    fun schedule(context: Context, attempt: Int, why: String, fromAppStart: Boolean = false) {
        val delay = delayForAttempt(attempt)
        if (delay == null) {
            log(context, "keep-alive: gave up starting after $MAX_ATTEMPTS retries ($why); not retrying any more")
            // The give-up is told, never silent (G07 §2.1): 4741 with Restart now, unless the keep-alive came up meanwhile.
            val app = context.applicationContext ?: context
            KeepAliveStartLog.worker { KeepAliveDownNotice.evaluateAndPost(app, KeepAliveDownNotice.Trigger.GAVE_UP) }
            KeepAliveBackupAlarm.armAsync(app, "retry give-up") // #362: the chain ends, the backup alarm keeps looking
            return
        }
        runCatching {
            val request = OneTimeWorkRequestBuilder<KeepAliveRetryWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setInputData(Data.Builder().putInt(KEY_ATTEMPT, attempt).putLong(KEY_QUEUED_AT, System.currentTimeMillis()).putLong(KEY_DELAY_MS, delay).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, workPolicy(fromAppStart), request)
            markPending(context, true)
            log(context, "keep-alive: start retry $attempt of $MAX_ATTEMPTS queued in ${delay / 60_000} min ($why)")
        }.onFailure { log(context, "keep-alive: could not queue the start retry ($why): ${it.javaClass.simpleName}") }
    }

    private const val PENDING_PREFS = "cv_keep_alive_retry"
    private const val KEY_PENDING = "pending"

    /** A hint, not a record: a lost "true" costs one wake of the retry, a lost "false" one harmless cancel. */
    private fun markPending(context: Context, pending: Boolean) {
        runCatching { context.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_PENDING, pending).apply() }
    }

    private fun isPending(context: Context): Boolean =
        runCatching { context.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PENDING, false) }.getOrDefault(true)

    /** The service is up: drops the queued retry only when one was queued, so a normal start costs no WorkManager write. */
    fun cancelIfPending(context: Context) {
        if (isPending(context)) cancel(context, "the keep-alive is running")
    }

    /** Drops a queued retry (the keep-alive was stopped on purpose). Says so only when one was queued: a normal stop adds no line. */
    @LegacyAlwaysOnLine
    fun cancel(context: Context, why: String = "the keep-alive was stopped on purpose") {
        if (isPending(context)) log(context, "keep-alive: queued start retry cancelled ($why)")
        markPending(context, false)
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME) }
            .onFailure { AppLogger.w(TAG, "Could not cancel the start retry: ${it.message}") }
    }

    @LegacyAlwaysOnLine
    private fun log(context: Context, line: String) {
        AppLogger.i(TAG, line)
        runCatching { TransportTimeline.event(context, line) } // always-on: reaches reports with debug logging off
    }

    /** Runs one retry: starts the keep-alive again unless it is already up or the user switched recording off. */
    class KeepAliveRetryWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
        /** The job was stopped before it finished (our own cancel, constraints, standby): never silent. */
        override fun onStopped() {
            log(applicationContext, "keep-alive: start retry ${inputData.getInt(KEY_ATTEMPT, 1)} was stopped before it finished (cancelled, or its constraints no longer met)")
        }

        override fun doWork(): Result {
            val app = applicationContext
            KeepAliveStartLog.flushPending(app)
            markPending(app, false) // this run is the queued retry; a refusal below queues the next one
            val attempt = inputData.getInt(KEY_ATTEMPT, 1)
            val stopped = runCatching { AppPreferences(app).getRecordingState() == RecordingState.STOPPED }.getOrDefault(false)
            if (!needsRetry(running = DaemonKeepAliveService.isRunning, userStopped = stopped)) {
                log(app, "keep-alive: start retry $attempt not needed (running=${DaemonKeepAliveService.isRunning} userStopped=$stopped)")
                return Result.success()
            }
            // The delay this retry was really queued with (BabApps #423); a request queued before it was stored has the constant.
            val plannedMs = inputData.getLong(KEY_DELAY_MS, RETRY_DELAY_MS)
            val lateByMs = System.currentTimeMillis() - inputData.getLong(KEY_QUEUED_AT, 0L) - plannedMs
            val lateNote = if (inputData.getLong(KEY_QUEUED_AT, 0L) > 0L && lateByMs > LATE_AFTER_MS) {
                // WorkManager held it (app standby, Doze, process kill): say when it finally ran.
                "; start retry $attempt ran ${(lateByMs + plannedMs) / 60_000} min after it was queued (planned ${plannedMs / 60_000} min): the system deferred it"
            } else ""
            log(app, "keep-alive: start retry $attempt of $MAX_ATTEMPTS$lateNote")
            if (com.baba.callvault.server.ModeSwitchRunner.isSwitchRunning()) {
                // Not a refusal (r2): the switch starts the keep-alive at its end. The same attempt again, nothing counted or posted.
                log(app, "keep-alive: start retry $attempt deferred: a mode switch is running")
                schedule(app, attempt, "a mode switch is running")
                return Result.success()
            }
            val accepted = DaemonKeepAliveService.startOnce(app, attempt)
            if (accepted) {
                log(app, "keep-alive: start retry $attempt allowed: the foreground start was accepted (batteryExempt=${KeepAliveAppStartGate.exemptNow(app) ?: "unknown"})")
            } else {
                // A WorkManager job holds no foreground-start exemption (no exact-alarm permission is declared either), so
                // without the battery allow-list this refusal is the platform's rule, not a fault (BabApps #421).
                log(app, "keep-alive: start retry $attempt refused (batteryExempt=${KeepAliveAppStartGate.exemptNow(app) ?: "unknown"}): a background job has no foreground-start exemption without the battery exemption (known limit)")
                // Remembered when nothing at all could have let it through, so app start stops re-queueing chains (N2-124).
                KeepAliveGiveUp.noteRefusedRetry(app)
                // Told at once (G07 §2.1): this worker runs 3 min after the first refusal, there is no settle left to wait for.
                KeepAliveDownNotice.evaluateAndPost(app, KeepAliveDownNotice.Trigger.RETRY)
                schedule(app, attempt + 1, "start refused again")
            }
            return Result.success()
        }
    }
}
