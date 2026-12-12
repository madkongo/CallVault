/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The ONE owner of `setForeground` in the app (BabApps #576, ForegroundAfterEarlyExitsGuardTest).
 *
 * **What the 2.10.0 bytecode says** (`javap -c` of `androidx.work.impl.Processor` and
 * `androidx.work.impl.foreground.SystemForegroundDispatcher`, checked again for round 2):
 * - `Processor.startForeground` puts the work into its foreground map and calls `ContextCompat.startForegroundService` with
 *   ACTION_START_FOREGROUND. `SystemForegroundDispatcher.onStartCommand` handles that action by `handleStartForeground` and then
 *   `handleNotify` in the SAME call, on the main thread, and `handleNotify` calls `Callback.startForeground`. So the service's own
 *   `startForeground` runs inside the first `onStartCommand` of a start, and a stop that is queued AFTER that start can never beat it.
 * - A work that ends (a result, or a cancellation) reaches `Processor.cleanUpWorkerUnsafe`: it removes the work from the foreground
 *   map and, when the map is now empty, `stopForegroundService` sends ACTION_STOP_FOREGROUND with `Context.startService`. On a
 *   cancellation this happens BEFORE `WorkerWrapper.interrupt`, so before the worker's coroutine learns of it. `handleStop` calls
 *   `Callback.stop`: `stopForeground` and an unconditional `stopSelf()`.
 * - The crash is therefore an ORDER of two different starts, not one run's start and stop: run A ends and its STOP is queued, and
 *   run B's START (a new `startForegroundService`, which makes Android wait for a `startForeground`) is queued after it. The
 *   service handles STOP, calls `stopSelf()`, and Android brings it down with B's start still pending: ForegroundServiceDidNotStart
 *   InTimeException on Android 12+. A loop of runs that each promote and end within a second makes that order likely (about one run
 *   in a hundred was measured on the phone in #576). The round 1 text blamed a start and stop of one run, and a wait for the
 *   notification; that cannot happen, since the start is delivered first.
 *
 * **The rule.** (1) A worker does every quick early exit BEFORE its first [promote], so a run that ends at once never starts the
 * service. (2) [promote] first lets any earlier promoted worker that is ending or stopped wind down ([awaitWindDown]): a START is
 * never queued behind a STOP that is on its way. A worker that is still running is joined at once (the service stays up for it,
 * and its end finds this worker in the map and sends no STOP). (3) [settling] wraps the whole `doWork`: its `finally` (a result, a
 * throw, a cancellation) keeps this run in the registry while it ends, and waits, as a second layer, until its own notification is
 * on screen, for at most [MAX_SETTLE_MS] from the promotion.
 *
 * What stays open (told in the report, not hidden): between `Processor.cleanUpWorkerUnsafe` sending a STOP and `interrupt` marking the
 * worker stopped there is no await, a few microseconds; a run promoting inside exactly that gap joins a service that is about to stop.
 * Not closable from this app, since the Processor's foreground map is private.
 *
 * One instance per worker run; its fields are written by the worker's own coroutine only.
 */
internal class ForegroundPromotion(private val worker: CoroutineWorker) {

    /** The notification id of this run's first promotion, and when it was made. Written BEFORE `setForeground`, so a cancel inside it still settles. */
    private var promotedId: Int? = null
    private var promotedAtMs = 0L

    /** Set when this run's [settling] `finally` starts: it is ending, and its STOP may be sent any moment. */
    @Volatile
    private var ending = false

    /** Goes foreground with [info]. A failure (a refusal on Android 12+, a notification problem) is returned, never thrown; a cancellation propagates. */
    suspend fun promote(info: ForegroundInfo): Result<Unit> {
        awaitWindDown()
        val first = promotedId == null
        if (first) {
            promotedId = info.notificationId
            promotedAtMs = clock()
            live += this
        }
        val outcome = runCatchingSuspend { worker.setForeground(info) }
        // A refusal started no service: nothing is waited for. (A cancellation never gets here: it keeps the record, and settles.)
        if (first && outcome.isFailure) {
            promotedId = null
            live -= this
        }
        return outcome
    }

    /** Runs [block] and, whatever way it ends, holds the return until the foreground start has settled. */
    suspend fun <T> settling(block: suspend () -> T): T = try {
        block()
    } finally {
        ending = true
        // NonCancellable: a cancelled run is exactly the one whose STOP is already on its way.
        withContext(NonCancellable) {
            try {
                settle()
            } finally {
                live -= this@ForegroundPromotion
                lastEndAtMs = clock()
            }
        }
    }

    /**
     * Waits (at most [MAX_WIND_DOWN_MS]) while an earlier promoted worker is ending or stopped, or returned less than [QUIET_MS] ago:
     * its STOP is sent, or about to be, and this run's START must not be queued behind it. A running, unstopped worker is joined.
     */
    private suspend fun awaitWindDown() {
        val startedAt = clock()
        while (true) {
            val others = live.filter { it !== this }
            if (others.any { !it.ending && !it.worker.isStopped }) return
            val winding = others.isNotEmpty()
            val sinceEnd = clock() - lastEndAtMs
            if (!winding && (lastEndAtMs == Long.MIN_VALUE || sinceEnd >= QUIET_MS)) break
            val waited = clock() - startedAt
            if (waited >= MAX_WIND_DOWN_MS) break
            delay(minOf(POLL_MS, MAX_WIND_DOWN_MS - waited))
        }
        val waited = clock() - startedAt
        if (waited >= POLL_MS) {
            runCatchingSuspend { CallEndLog.record(worker.applicationContext, SafeLine.of(LibraryLines.FOREGROUND_WAITED_FOR_STOP, Arg.count(waited.toInt()))) }
        }
    }

    private suspend fun settle() {
        val id = promotedId ?: return
        val context = worker.applicationContext
        // With notifications blocked there is nothing to see: the service is foreground all the same, and the wait would only cost time.
        if (!notificationsEnabled(context)) return
        while (true) {
            if (isShown(context, id)) return
            val left = MAX_SETTLE_MS - (clock() - promotedAtMs)
            if (left <= 0L) {
                AppLogger.w(TAG, "The foreground notification was not seen within ${MAX_SETTLE_MS}ms; returning")
                runCatchingSuspend { CallEndLog.record(context, SafeLine.of(LibraryLines.FOREGROUND_START_NOT_SEEN, Arg.count(MAX_SETTLE_MS.toInt()))) }
                return
            }
            delay(minOf(POLL_MS, left))
        }
    }

    companion object {
        private const val TAG = "CV:ForegroundPromotion"

        /** The longest a worker's return is held after its promotion. */
        const val MAX_SETTLE_MS = 3_000L
        const val POLL_MS = 50L

        /** After the last promoted worker returned, a new promotion waits this long: its STOP is sent and the service is going down. */
        const val QUIET_MS = 1_000L

        /** The most a promotion waits for the earlier ones to wind down; after it the run goes ahead (an always-on line says so). */
        const val MAX_WIND_DOWN_MS = 3_000L

        /** Promoted runs of this process that have not returned yet. */
        private val live = CopyOnWriteArrayList<ForegroundPromotion>()

        /** When the last promoted run returned (on [clock]); [Long.MIN_VALUE] before the first. */
        @Volatile
        private var lastEndAtMs = Long.MIN_VALUE

        /** Test seam: whether notification [id] is on screen. Unreadable counts as not yet (a bounded wait, never a skip). */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var isShown: (Context, Int) -> Boolean = { context, id ->
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
            }.getOrDefault(false)
        }

        /** Test seam: whether the app may show notifications at all. */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var notificationsEnabled: (Context) -> Boolean = { context ->
            runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }.getOrDefault(true)
        }

        /**
         * Milliseconds on the JVM's monotonic clock. Not SystemClock: under a paused test looper that clock stands still, and every wait
         * here is bounded by it, so two promotions in one test would wait for ever (two summary tests hung for 14 minutes).
         */
        private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

        /** Test seam: the clock (monotonic milliseconds). */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var clock: () -> Long = ::monotonicMs

        @androidx.annotation.VisibleForTesting
        internal fun resetForTest() {
            isShown = { context, id ->
                runCatching {
                    context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
                }.getOrDefault(false)
            }
            notificationsEnabled = { context -> runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }.getOrDefault(true) }
            clock = ::monotonicMs
            live.clear()
            lastEndAtMs = Long.MIN_VALUE
        }
    }
}
