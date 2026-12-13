/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.annotation.SuppressLint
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
import java.util.concurrent.atomic.AtomicBoolean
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
 * **The real signal (BabApps #576 M2).** `SystemForegroundService.getInstance()` is set in the service's `onCreate` and set to null in its
 * `stop()`, right before `stopSelf()` (WorkManager 2.10.0 bytecode, `javap -c` of the class). So while no earlier promoted run is live and
 * not ending, a non-null instance means the service is up with a STOP queued or being handled: this start waits until it is null, for at
 * most [MAX_WIND_DOWN_MS]. When the bound runs out the promotion is DEFERRED, not made (round 4: a START queued behind a STOP is the
 * crash, so going ahead after a time would only move it): [promote] returns [PromotionDeferred], the always-on log says so, and the
 * worker retries or holds its run (see each worker); its own later promotions look once, without waiting. A static read of the
 * instance on another thread may be stale, so a read that goes from up to down is read once more one [POLL_MS] later. The [QUIET_MS] after the last return stays as the
 * fallback for the two cases the instance cannot answer: it cannot be read (a changed WorkManager), or the last run ended before its
 * service was ever seen up, so its own START may still be queued.
 *
 * **Our own cancels.** A cancel the app issues reaches the worker only when WorkManager's serial executor runs the cancel task, so for a
 * moment the run still looks unstopped and a promotion could join it and queue its START behind the STOP. Every such cancel goes through
 * [PromotedWork], which calls [stopIssued] first: for [CANCEL_TASK_MS] a run promoted before it is not joined, and its promoter waits.
 *
 * What stays open (told in the report, not left out): a STOP that WorkManager itself sends when a CONSTRAINT of a promoted run is lost
 * (charger, network, battery, storage) cannot be seen before it is queued; see the constraint guard (PromotedWorkGuardTest) for why those
 * constraints stay on the request.
 *
 * One instance per worker run; its fields are written by the worker's own coroutine only.
 */
internal class ForegroundPromotion(private val worker: CoroutineWorker) {

    /** The notification id of this run's first promotion, and when it was made. Written BEFORE `setForeground`, so a cancel inside it still settles. */
    private var promotedId: Int? = null
    @Volatile
    private var promotedAtMs = 0L
    private var promotedChannelId: String? = null

    /** Set when this run's [settling] `finally` starts: it is ending, and its STOP may be sent any moment. */
    @Volatile
    private var ending = false

    /** Set once this run's promotion was deferred: its later promotions look once and do not wait again. */
    private var deferredBefore = false
    private var deferralTold = false

    /** True once a read of the service instance said "up" during this run's waits (the stale-read check needs to know). */
    private var serviceSeenUp = false

    /**
     * Goes foreground with [info]. A failure (a refusal on Android 12+, a notification problem) is returned, never thrown; a cancellation
     * propagates. Only the FIRST call of a run waits for the earlier runs: a later call (a progress update) only refreshes the
     * notification of a service this run already holds up (BabApps #576 L3). A wait that ran out returns a [PromotionDeferred] failure
     * and starts nothing: see [isDeferredPromotion].
     */
    suspend fun promote(info: ForegroundInfo): Result<Unit> {
        val first = promotedId == null
        if (first && !awaitWindDown()) return Result.failure(PromotionDeferred())
        if (first) {
            promotedId = info.notificationId
            promotedChannelId = info.notification.channelId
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
                // The end is stamped BEFORE this run leaves the registry, so a promoter never sees neither (BabApps #576 M2).
                lastEndAtMs = clock()
                lastEndSawService = sawService
                live -= this@ForegroundPromotion
            }
        }
    }

    /** True once this run saw its service up or its notification shown: the START it made was handled. */
    @Volatile
    private var sawService = false

    /** Whether a run that is promoted and neither ending, nor stopped, nor about to be stopped by one of our own cancels holds the service up. */
    private fun holdsServiceUp(cancelWindow: Boolean): Boolean =
        !ending && !worker.isStopped && !(cancelWindow && promotedAtMs <= stopIssuedAtMs)

    /**
     * Waits (at most [MAX_WIND_DOWN_MS]; not at all after a first deferral of this run) while an earlier promoted run is ending, stopped or
     * about to be stopped by a cancel of ours, or while the service is up with no run holding it (its STOP is queued or being handled):
     * this run's START must not be queued behind a STOP. A running run that holds the service is joined at once. Returns true when it is
     * safe to start; false when the wait ran out: the promotion is deferred (one always-on line per run) and nothing is started.
     */
    private suspend fun awaitWindDown(): Boolean {
        val budget = if (deferredBefore) 0L else MAX_WIND_DOWN_MS
        val startedAt = clock()
        var downConfirmed = false
        var go = true
        while (true) {
            val others = live.filter { it !== this }
            val cancelWindow = stopIssuedAtMs != Long.MIN_VALUE && clock() - stopIssuedAtMs < CANCEL_TASK_MS
            if (others.any { it.holdsServiceUp(cancelWindow) }) break
            val up = serviceUp()
            if (up == true) serviceSeenUp = true
            val mustWait = others.isNotEmpty() || serviceStillGoingDown(up)
            if (!mustWait) {
                // The instance is a static read on this thread: a "down" that follows an "up" is read once more before it is believed.
                if (serviceSeenUp && up == false && !downConfirmed) {
                    downConfirmed = true
                    delay(POLL_MS)
                    continue
                }
                break
            }
            downConfirmed = false
            val waited = clock() - startedAt
            if (waited >= budget) {
                go = false
                break
            }
            delay(minOf(POLL_MS, budget - waited))
        }
        val waited = clock() - startedAt
        if (!go) {
            deferredBefore = true
            if (!deferralTold) {
                deferralTold = true
                runCatchingSuspend { CallEndLog.record(worker.applicationContext, SafeLine.of(LibraryLines.FOREGROUND_START_DEFERRED, Arg.count(waited.toInt()))) }
            }
        } else if (waited >= POLL_MS) {
            runCatchingSuspend { CallEndLog.record(worker.applicationContext, SafeLine.of(LibraryLines.FOREGROUND_WAITED_FOR_STOP, Arg.count(waited.toInt()))) }
        }
        return go
    }

    /**
     * No promoted run holds the service. True while its STOP may still be ahead of a START made now: the service is up (the real signal,
     * [up]), or the signal cannot say (unreadable), or the last run ended before its own start was seen, and in both of those the quiet
     * period after its end has not passed.
     */
    private fun serviceStillGoingDown(up: Boolean?): Boolean {
        if (up == true) return true
        val lastEnd = lastEndAtMs
        if (lastEnd == Long.MIN_VALUE) return false
        val quiet = clock() - lastEnd < QUIET_MS
        return when {
            up == null -> { noteSignalUnreadable(); quiet }
            else -> quiet && !lastEndSawService
        }
    }

    private suspend fun settle() {
        val id = promotedId ?: return
        val context = worker.applicationContext
        if (serviceUp() == true) sawService = true
        // Nothing to see, so nothing to wait for: told once, as what it is, never as a start that was not seen.
        notShownReason(context)?.let { return tellNotShown(context, it) }
        var upSince = Long.MIN_VALUE
        while (true) {
            if (isShown(context, id)) {
                sawService = true
                return
            }
            // The service is up (its startForeground posted the notification in the same call) and the notification is still not on
            // screen after a short grace: the user dismissed it, or the system hides it. Not a start that was missed.
            if (serviceUp() == true) {
                sawService = true
                if (upSince == Long.MIN_VALUE) upSince = clock()
                if (clock() - upSince >= SHOWN_GRACE_MS) return tellNotShown(context, NotShownReason.DISMISSED)
            }
            val left = MAX_SETTLE_MS - (clock() - promotedAtMs)
            if (left <= 0L) {
                AppLogger.w(TAG, "The foreground notification was not seen within ${MAX_SETTLE_MS}ms; returning")
                runCatchingSuspend { CallEndLog.record(context, SafeLine.of(LibraryLines.FOREGROUND_START_NOT_SEEN, Arg.count(MAX_SETTLE_MS.toInt()))) }
                return
            }
            delay(minOf(POLL_MS, left))
        }
    }

    private fun notShownReason(context: Context): NotShownReason? = when {
        !notificationsEnabled(context) -> NotShownReason.NOTIFICATIONS_OFF
        channelBlocked(context, promotedChannelId) -> NotShownReason.CHANNEL_BLOCKED
        else -> null
    }

    private suspend fun tellNotShown(context: Context, reason: NotShownReason) {
        if (!toldNotShown.add(reason)) return
        runCatchingSuspend { CallEndLog.record(context, SafeLine.of(LibraryLines.FOREGROUND_NOTIFICATION_NOT_SHOWN, Arg.code(reason))) }
    }

    /** Why a promoted run's notification is not on screen although its service is foreground. */
    internal enum class NotShownReason { NOTIFICATIONS_OFF, CHANNEL_BLOCKED, DISMISSED }

    companion object {
        private const val TAG = "CV:ForegroundPromotion"

        /** The longest a worker's return is held after its promotion. */
        const val MAX_SETTLE_MS = 3_000L
        const val POLL_MS = 50L

        /** The fallback, where the service state cannot answer: after the last promoted worker returned, a new promotion waits this long. */
        const val QUIET_MS = 1_000L

        /** How long a cancel of ours may sit in WorkManager's executor before it reaches the worker: a run promoted before it is not joined. */
        const val CANCEL_TASK_MS = 2_000L

        /** How long a notification may lag behind its service being up before it counts as not shown. */
        const val SHOWN_GRACE_MS = 300L

        /** The most a promotion waits for the earlier ones to wind down; after it the promotion is deferred (an always-on line says so). */
        const val MAX_WIND_DOWN_MS = 3_000L

        /** Promoted runs of this process that have not returned yet. */
        private val live = CopyOnWriteArrayList<ForegroundPromotion>()

        /** When the last promoted run returned (on [clock]); [Long.MIN_VALUE] before the first. */
        @Volatile
        private var lastEndAtMs = Long.MIN_VALUE

        /** Whether the run that ended last had seen its service up. */
        @Volatile
        private var lastEndSawService = false

        /** When an app-issued cancel of work that may be foreground was last made ([PromotedWork]); [Long.MIN_VALUE] before the first. */
        @Volatile
        private var stopIssuedAtMs = Long.MIN_VALUE

        private val toldNotShown: MutableSet<NotShownReason> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        private val signalUnreadableTold = AtomicBoolean(false)

        /**
         * An app-issued cancel of work that may be in the foreground is about to be made ([PromotedWork]): the live runs are marked as
         * stopping from now, before the cancel is queued, so the next promoter waits for their STOP instead of queueing its START behind it.
         */
        fun stopIssued() {
            if (live.isEmpty()) return
            val now = clock()
            lastEndAtMs = now
            stopIssuedAtMs = now
        }

        /** The real signal: whether WorkManager's foreground service instance exists. Null when it cannot be read. */
        @SuppressLint("RestrictedApi")
        private fun defaultServiceUp(): Boolean? = try {
            androidx.work.impl.foreground.SystemForegroundService.getInstance() != null
        } catch (_: LinkageError) {
            null
        }

        @androidx.annotation.VisibleForTesting
        internal fun liveCountForTest(): Int = live.size

        /** Test seam: whether WorkManager's foreground service is up (its instance set; nulled in its stop()). Null = unreadable. */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var serviceUp: () -> Boolean? = ::defaultServiceUp

        private fun defaultChannelBlocked(context: Context, channelId: String?): Boolean = runCatching {
            channelId != null &&
                context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(channelId)?.importance == NotificationManager.IMPORTANCE_NONE
        }.getOrDefault(false)

        /** Test seam: whether the notification channel [channelId] is switched off by the user. */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var channelBlocked: (Context, String?) -> Boolean = ::defaultChannelBlocked

        private fun noteSignalUnreadable() {
            if (signalUnreadableTold.compareAndSet(false, true)) AppLogger.w(TAG, "The foreground service state is unreadable; the quiet period is used")
        }
        /**
         * WorkManager's foreground notification has NO tag, so a notification with the same id and a tag is someone else's: it must not
         * end the wait (a promotion that does not wait is a promotion without its protection).
         */
        @androidx.annotation.VisibleForTesting
        internal fun isOurs(postedId: Int, postedTag: String?, id: Int): Boolean = postedId == id && postedTag == null

        /** Test seam: whether notification [id] is on screen. Unreadable counts as not yet (a bounded wait, never a skip). */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var isShown: (Context, Int) -> Boolean = { context, id ->
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { isOurs(it.id, it.tag, id) } == true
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
                    context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { isOurs(it.id, it.tag, id) } == true
                }.getOrDefault(false)
            }
            notificationsEnabled = { context -> runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }.getOrDefault(true) }
            clock = ::monotonicMs
            serviceUp = ::defaultServiceUp
            channelBlocked = ::defaultChannelBlocked
            toldNotShown.clear()
            signalUnreadableTold.set(false)
            live.clear()
            lastEndAtMs = Long.MIN_VALUE
            lastEndSawService = false
            stopIssuedAtMs = Long.MIN_VALUE
        }
    }
}

/**
 * What [ForegroundPromotion.promote] returns when the wait for the previous foreground service ran out: no start was queued, so the run
 * is not promoted and must retry or hold its work (a worker that cannot, carries on without the foreground, as after a refusal).
 */
internal class PromotionDeferred : IllegalStateException("the foreground start is deferred: the previous foreground service is still winding down")

/** True when this outcome of [ForegroundPromotion.promote] is a deferral (the run must not go on as if promoted). */
internal fun Result<Unit>.isDeferredPromotion(): Boolean = exceptionOrNull() is PromotionDeferred
