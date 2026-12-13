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
import com.baba.callvault.utils.ForegroundRegistry.Entry
import com.baba.callvault.utils.ForegroundRegistry.StartState
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The ONE owner of `setForegroundAsync` in the app (BabApps #576 redesign r8, ForegroundAfterEarlyExitsGuardTest).
 *
 * **The crash.** WorkManager's foreground service handles a STOP (a run's end with the foreground map empty), calls `stopSelf()`, and is
 * brought down with a later run's START still pending: ForegroundServiceDidNotStartInTimeException. So the invariant: **this process calls
 * `setForegroundAsync` only when no STOP of SystemForegroundService can be ahead of the START it queues.** It holds in exactly two ways:
 * - **Join (S2, D3):** another run A of ours, whose own START reached Processor's foreground map, is running, unmarked by our cancels,
 *   unconstrained, not stopped, and still held by Processor. The join check and our `setForegroundAsync` (which queues its task on
 *   WorkManager's FIFO serial executor before it returns, §8 F2) are one [ForegroundRegistry.joinLock] section, and A sets ENDING under
 *   that lock as the first act of its [settling] finally. WorkManager queues A's resolution only after A's doWork returned (F3), so our
 *   START runs before A's cleanup, with A still in the map, and A's end sends no STOP.
 * - **DOWN (S3-S6, D6):** no run of ours can still send a STOP (every entry stopped owing, S4) and the STOP probe
 *   ([ForegroundDownProbe]) proved Android's record holds no start. Decided under [promotionLock], one first promotion at a time.
 *
 * Every wait has a budget ([ATTEMPT_BUDGET_MS]) that ends in a deferral with its cause ([PromotionDeferred]); [DEFER_LIMIT] deferrals in
 * a row end in carrying on without the foreground ([NotPromoted]). Each run gets one decision (D13): later calls return it at once, or,
 * after a success, update the notification while the run is running, not stopped and still held by Processor (the `!isStopped` checks
 * are load-bearing, §8 F27). [settling] wraps the whole doWork: its finally marks the run ENDING, waits (bounded) until its notification
 * is on screen, and starts the owed watcher ([ForegroundRegistry.watch]).
 *
 * One instance per worker run; its fields are written by the worker's own coroutine (the entry under the join lock).
 */
internal class ForegroundPromotion(private val worker: CoroutineWorker) {

    /** The notification this run's START showed, and when it was queued: the settle wait's subject. Null: nothing to settle. */
    @Volatile
    private var settleId: Int? = null

    @Volatile
    private var promotedAtMs = 0L
    private var promotedChannelId: String? = null

    /** The run's one decision (D13). */
    private var decision: Result<Unit>? = null

    /** This run's registry entry: made in the same join-lock section as its `setForegroundAsync` (D1). */
    @Volatile
    private var entry: Entry? = null

    /** The START this run queued, or what the call threw. */
    private var startFuture: ListenableFuture<Void>? = null
    private var startThrown: Throwable? = null

    private val context: Context get() = worker.applicationContext

    /**
     * Goes foreground with [info]: one decision per run (D13). A refusal, a deferral ([PromotionDeferred]) or a [NotPromoted] is returned,
     * never thrown; a cancellation of the caller propagates.
     */
    suspend fun promote(info: ForegroundInfo): Result<Unit> {
        decision?.let { return later(info, it) }
        val outcome = decide(info)
        decision = outcome
        return outcome
    }

    /** A later call of a run that already decided (D13). */
    private suspend fun later(info: ForegroundInfo, first: Result<Unit>): Result<Unit> {
        if (first.isFailure) return first
        val mine = entry ?: return first
        // As in S2, read Processor outside joinLock. Recheck ownership and marks atomically with enqueue.
        val owes = ForegroundRegistry.readOwes(context, mine)
        return try {
            val update = synchronized(ForegroundRegistry.joinLock) {
                if (!owes || !ForegroundRegistry.canUpdateLocked(mine)) return Result.failure(NotPromoted(NotPromotedCause.STOPPED))
                worker.setForegroundAsync(info)
            }
            awaitVoid(update)
            Result.success(Unit)
        } catch (c: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(c)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private suspend fun decide(info: ForegroundInfo): Result<Unit> {
        if (seamMissing) return notPromoted(NotPromotedCause.SEAM_MISSING)
        if (worker.isStopped) return notPromoted(NotPromotedCause.STOPPED)
        val spec = when (val read = readOwnSpec()) {
            is SpecRead.Found -> read.spec
            is SpecRead.Missing -> return notPromoted(read.cause)
        }
        val constrained = WorkManagerInternals.hasConstraints(spec)
        val startedAt = clock()
        tryJoin(info, spec, constrained)?.let { return awaitStart(it) }
        return when (val step = firstPromotion(info, spec, constrained, startedAt)) {
            is Step.Done -> step.result
            is Step.Started -> awaitStart(step.entry)
        }
    }

    private sealed interface SpecRead {
        class Found(val spec: Any) : SpecRead
        class Missing(val cause: NotPromotedCause) : SpecRead
    }

    /** S1: Processor's WorkSpec instance of this run (D2, D9). */
    private fun readOwnSpec(): SpecRead {
        val spec = try {
            ForegroundServiceStop.runningSpec(context, worker.id)
        } catch (e: LinkageError) {
            seamMissing = true
            return SpecRead.Missing(NotPromotedCause.SEAM_MISSING)
        } catch (e: ForegroundServiceStop.SeamMissing) {
            seamMissing = true
            return SpecRead.Missing(NotPromotedCause.SEAM_MISSING)
        } catch (e: RuntimeException) {
            return SpecRead.Missing(NotPromotedCause.SEAM_MISSING)
        }
        if (spec != null) return SpecRead.Found(spec)
        return SpecRead.Missing(if (worker.isStopped) NotPromotedCause.STOPPED else NotPromotedCause.SEAM_MISSING)
    }

    /**
     * S2: joins a run whose own START reached Processor's map. Its owes read comes first, outside any lock; the in-memory conditions,
     * `!isStopped` (load-bearing, §8 F27) included, are checked again under the join lock, in the same section as our START.
     */
    private suspend fun tryJoin(info: ForegroundInfo, spec: Any, constrained: Boolean): Entry? {
        for (candidate in ForegroundRegistry.joinCandidates()) {
            if (!ForegroundRegistry.readOwes(context, candidate)) continue
            beforeJoinLockForTest()
            val joined = synchronized(ForegroundRegistry.joinLock) {
                if (!candidate.joinableLocked()) null else registerLocked(spec, constrained).also { queueStart(it, info) }
            }
            if (joined != null) {
                afterJoinSectionForTest()
                return joined
            }
        }
        return null
    }

    private sealed interface Step {
        class Done(val result: Result<Unit>) : Step
        class Started(val entry: Entry) : Step
    }

    /** S3-S6: one first promotion at a time, each wait inside [ATTEMPT_BUDGET_MS] from [startedAt]. */
    private suspend fun firstPromotion(info: ForegroundInfo, spec: Any, constrained: Boolean, startedAt: Long): Step {
        val deadline = startedAt + ATTEMPT_BUDGET_MS
        val lock = promotionLock
        withTimeoutOrNull((deadline - clock()).coerceAtLeast(1L)) { lock.lock() } ?: return Step.Done(defer(DeferCause.LOCK_BUSY, startedAt))
        try {
            awaitNoBlocker(info, spec, constrained, startedAt, deadline)?.let { return it }
            return when (val outcome = ForegroundDownProbe.prove(context, deadline).outcome) {
                ForegroundDownProbe.Outcome.Down -> {
                    deferralsInRow.set(0)
                    Step.Started(synchronized(ForegroundRegistry.joinLock) { registerLocked(spec, constrained).also { queueStart(it, info) } })
                }
                ForegroundDownProbe.Outcome.Restricted -> Step.Done(notPromoted(NotPromotedCause.RESTRICTED))
                is ForegroundDownProbe.Outcome.Defer -> Step.Done(defer(outcome.cause, startedAt))
            }
        } finally {
            lock.unlock()
        }
    }

    /**
     * S4: waits until no entry owes, retrying the join each poll (an owing entry that is joinable is joined, never probed past). Null: none
     * owes, go to the probe.
     */
    private suspend fun awaitNoBlocker(info: ForegroundInfo, spec: Any, constrained: Boolean, startedAt: Long, deadline: Long): Step? {
        while (true) {
            tryJoin(info, spec, constrained)?.let { return Step.Started(it) }
            val owing = ForegroundRegistry.firstOwing(context) ?: return null
            // Joinable since the join pass (its START reached the map): it still owes, so it is waited on, and the next pass joins it.
            val cause = synchronized(ForegroundRegistry.joinLock) { if (owing.joinableLocked()) DeferCause.OWED_STOP else owing.causeLocked() }
            val left = deadline - clock()
            if (left <= 0L) return Step.Done(defer(cause, startedAt))
            delay(minOf(POLL_MS, left))
        }
    }

    /** Makes this run's entry. Under the join lock, in the same section as [queueStart] (D1). */
    private fun registerLocked(spec: Any, constrained: Boolean): Entry =
        Entry(worker, spec, constrained).also {
            ForegroundRegistry.addLocked(it)
            entry = it
        }

    /** Queues this run's START (`setForegroundAsync` queues its task before it returns, §8 F2). Under the join lock. */
    private fun queueStart(mine: Entry, info: ForegroundInfo) {
        settleId = info.notificationId
        promotedChannelId = info.notification.channelId
        promotedAtMs = clock()
        deferralsInRow.set(0)
        try {
            startFuture = worker.setForegroundAsync(info)
        } catch (e: RuntimeException) {
            startThrown = e
            mine.start = StartState.NOT_IN_MAP
        }
    }

    /** S7: awaits the START outside every lock and classifies it (§8 F4). */
    private suspend fun awaitStart(mine: Entry): Result<Unit> {
        val future = startFuture ?: return refused(mine, StartState.NOT_IN_MAP, startThrown ?: IllegalStateException("no start was queued"))
        return try {
            awaitVoid(future)
            setStart(mine, StartState.IN_MAP)
            Result.success(Unit)
        } catch (c: CancellationException) {
            setStart(mine, StartState.NOT_IN_MAP)
            // Our own cancellation: the START may already be on its way, so the run still settles.
            currentCoroutineContext().ensureActive()
            refused(mine, StartState.NOT_IN_MAP, c)
        } catch (t: Throwable) {
            refused(mine, if (isStartRefusal(t)) StartState.IN_MAP else StartState.NOT_IN_MAP, t)
        }
    }

    private fun refused(mine: Entry, state: StartState, failure: Throwable): Result<Unit> {
        setStart(mine, state)
        settleId = null
        return Result.failure(failure)
    }

    private fun setStart(mine: Entry, state: StartState) = synchronized(ForegroundRegistry.joinLock) { mine.start = state }

    private fun defer(cause: DeferCause, startedAt: Long): Result<Unit> {
        if (deferralsInRow.get() >= DEFER_LIMIT) return notPromoted(NotPromotedCause.DEFER_LIMIT)
        deferralsInRow.incrementAndGet()
        val waited = (clock() - startedAt).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        if (told.add("deferred:" + cause.name)) record(SafeLine.of(LibraryLines.FOREGROUND_START_DEFERRED, Arg.count(waited), Arg.code(cause)))
        return Result.failure(PromotionDeferred(cause))
    }

    private fun notPromoted(cause: NotPromotedCause): Result<Unit> {
        if (told.add("not:" + cause.name)) record(SafeLine.of(LibraryLines.FOREGROUND_NOT_PROMOTED, Arg.code(cause)))
        return Result.failure(NotPromoted(cause))
    }

    private fun record(line: SafeLine) {
        runCatching { CallEndLog.record(context, line) }.onFailure { AppLogger.w(TAG, "A foreground line was not written: ${it.javaClass.simpleName}") }
    }

    /** Runs [block] and, whatever way it ends, marks this run ENDING first, then holds the return until the start has settled (S8). */
    suspend fun <T> settling(block: suspend () -> T): T = try {
        block()
    } finally {
        val mine = entry
        if (mine != null) synchronized(ForegroundRegistry.joinLock) { mine.ending = true }
        // NonCancellable: a cancelled run is exactly the one whose STOP is already on its way.
        withContext(NonCancellable) {
            try {
                settle()
            } finally {
                if (mine != null) ForegroundRegistry.watch(context, mine)
            }
        }
    }

    private suspend fun settle() {
        val id = settleId ?: return
        // Nothing to see, so nothing to wait for: told once, as what it is, never as a start that was not seen.
        notShownReason(context)?.let { return tellNotShown(context, it) }
        var upSince = Long.MIN_VALUE
        while (true) {
            if (isShown(context, id)) return
            // The service is up (its startForeground posted the notification in the same call) and the notification is still not on
            // screen after a short grace: the user dismissed it, or the system hides it. Not a start that was missed.
            if (serviceUp() == true) {
                if (upSince == Long.MIN_VALUE) upSince = clock()
                if (clock() - upSince >= SHOWN_GRACE_MS) return tellNotShown(context, NotShownReason.DISMISSED)
            }
            val left = MAX_SETTLE_MS - (clock() - promotedAtMs)
            if (left <= 0L) {
                AppLogger.w(TAG, "The foreground notification was not seen within ${MAX_SETTLE_MS}ms; returning")
                record(SafeLine.of(LibraryLines.FOREGROUND_START_NOT_SEEN, Arg.count(MAX_SETTLE_MS.toInt())))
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

    private fun tellNotShown(context: Context, reason: NotShownReason) {
        if (!toldNotShown.add(reason)) return
        record(SafeLine.of(LibraryLines.FOREGROUND_NOTIFICATION_NOT_SHOWN, Arg.code(reason)))
    }

    /** Why a promoted run's notification is not on screen although its service is foreground. */
    internal enum class NotShownReason { NOTIFICATIONS_OFF, CHANNEL_BLOCKED, DISMISSED }

    /** Why a promotion was deferred: the always-on lines say which (D10, §7 Changed). */
    internal enum class DeferCause {
        /** A run of ours still owes its STOP and cannot be joined (START pending or not in the map, ending, or stopped). */
        OWED_STOP,

        /** The probe never saw the record (an invisible delayed start or pending restart). */
        DOWN_NOT_PROVEN,

        /** The record stayed listed after our STOP: the service did not handle it in time. */
        STOP_NOT_HANDLED,

        /** A cancel or replace of ours was still in flight. */
        CANCEL_IN_FLIGHT,

        /** A run with WorkManager constraints still owes: its constraint STOP cannot be seen before it is queued (D5). */
        CONSTRAINED_RUN,

        /** Another first promotion held the lock for this attempt's whole budget. */
        LOCK_BUSY,

        /** A probe send or read could not answer. */
        PROBE_UNKNOWN,
    }

    /** Why a run goes on without the foreground (D9, D12, §2). */
    internal enum class NotPromotedCause { STOPPED, SEAM_MISSING, RESTRICTED, DEFER_LIMIT }

    companion object {
        private const val TAG = "CV:ForegroundPromotion"

        /** The longest a worker's return is held after its promotion. */
        const val MAX_SETTLE_MS = 3_000L
        const val POLL_MS = 100L

        /** How long a notification may lag behind its service being up before it counts as not shown. */
        const val SHOWN_GRACE_MS = 300L

        /** S3-S5 share one budget per attempt; small against a 30 s back-off (Q13: chosen, not measured). */
        const val ATTEMPT_BUDGET_MS = 6_000L

        /** How long the owed watcher (S9) reads an ended run. */
        const val OWED_WATCH_MS = 10_000L

        /** The app-start watch (S10): a restart posts at attach, so an orphan appears within the app's first seconds (§8 F28). */
        const val ORPHAN_POLL_MS = 500L
        const val ORPHAN_WATCH_MS = 10_000L

        /** Deferrals in a row (process-wide, D12) after which a run carries on without the foreground. */
        const val DEFER_LIMIT = 5

        /** One first promotion (and one orphan sweep) at a time in the process (S3, S11). */
        @Volatile
        internal var promotionLock = Mutex()

        /** Deferrals since the last START queued or DOWN proven (S13, D12). */
        private val deferralsInRow = AtomicInteger()

        /** Processor unreadable for the process (LinkageError, WorkManager not initialised): no START, no STOP (D9). */
        @Volatile
        private var seamMissing = false

        /** Once per process per (line, cause) (D10). */
        private val told: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val toldNotShown: MutableSet<NotShownReason> = ConcurrentHashMap.newKeySet()

        /** The settle diagnostic's read of WorkManager's static: true means a service instance exists in this process. */
        private fun defaultServiceUp(): Boolean? = try {
            ForegroundServiceStop.instanceUp()
        } catch (_: LinkageError) {
            null
        }

        /** Test seam: whether WorkManager's foreground service instance exists (settle's DISMISSED check only, D3). Null = unreadable. */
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

        /**
         * WorkManager's foreground notification has NO tag, so a notification with the same id and a tag is someone else's (#582's 4764):
         * it must not end the wait.
         */
        @androidx.annotation.VisibleForTesting
        internal fun isOurs(postedId: Int, postedTag: String?, id: Int): Boolean = postedId == id && postedTag == null

        private fun defaultIsShown(context: Context, id: Int): Boolean = runCatching {
            context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { isOurs(it.id, it.tag, id) } == true
        }.getOrDefault(false)

        /** Test seam: whether notification [id] is on screen. Unreadable counts as not yet (a bounded wait, never a skip). */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var isShown: (Context, Int) -> Boolean = ::defaultIsShown

        /** Test seam: whether the app may show notifications at all. */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var notificationsEnabled: (Context) -> Boolean = { context ->
            runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }.getOrDefault(true)
        }

        /**
         * Milliseconds on the JVM's monotonic clock. Not SystemClock: under a paused test looper that clock stands still, and every wait
         * here is bounded by it.
         */
        private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

        /** Test seam: the clock (monotonic milliseconds). */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var clock: () -> Long = ::monotonicMs

        /** Test hook: between a join candidate's owes read and the join lock (T16c). */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var beforeJoinLockForTest: suspend () -> Unit = {}

        /** Test hook: right after a join section that queued a START (T4, T16). */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var afterJoinSectionForTest: suspend () -> Unit = {}

        @androidx.annotation.VisibleForTesting
        internal fun deferralsInRowForTest(): Int = deferralsInRow.get()

        @androidx.annotation.VisibleForTesting
        internal fun resetForTest() {
            isShown = ::defaultIsShown
            notificationsEnabled = { context -> runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }.getOrDefault(true) }
            clock = ::monotonicMs
            serviceUp = ::defaultServiceUp
            channelBlocked = ::defaultChannelBlocked
            beforeJoinLockForTest = {}
            afterJoinSectionForTest = {}
            promotionLock = Mutex()
            deferralsInRow.set(0)
            seamMissing = false
            told.clear()
            toldNotShown.clear()
            ForegroundRegistry.resetForTest()
            ForegroundServiceStop.resetForTest()
            ForegroundDownProbe.resetForTest()
        }
    }
}

/** Starts [future]'s wait; never cancels the START itself (it is already queued). */
private suspend fun awaitVoid(future: ListenableFuture<Void>) {
    if (future.isDone) {
        doneValue(future)
        return
    }
    suspendCancellableCoroutine<Unit> { cont -> listen(future, cont) }
}

private fun listen(future: ListenableFuture<Void>, cont: kotlinx.coroutines.CancellableContinuation<Unit>) {
    future.addListener({
        try {
            doneValue(future)
            cont.resumeWith(Result.success(Unit))
        } catch (t: Throwable) {
            cont.resumeWith(Result.failure(t))
        }
    }, java.util.concurrent.Executor { it.run() })
}

/** The completed future's outcome: its cause when it failed. Called only on a done future, so the zero wait never waits. */
private fun doneValue(future: ListenableFuture<Void>) {
    try {
        future.get(0L, java.util.concurrent.TimeUnit.MILLISECONDS)
    } catch (e: java.util.concurrent.ExecutionException) {
        throw e.cause ?: e
    }
}

/** A START that reached Processor's map and was then refused by `startForegroundService` (§8 F4, S7). */
private fun isStartRefusal(t: Throwable): Boolean {
    if (t is SecurityException) return true
    var c: Class<*>? = t.javaClass
    while (c != null) {
        if (c.name == "android.app.ForegroundServiceStartNotAllowedException") return true
        c = c.superclass
    }
    return false
}

/**
 * What [ForegroundPromotion.promote] returns when no start could yet be queued with no STOP ahead of it: nothing was started, and the run
 * retries or holds its work (a worker that cannot carries on without the foreground, as after a refusal). [reason] says why.
 */
internal class PromotionDeferred(val reason: ForegroundPromotion.DeferCause) :
    IllegalStateException("the foreground start is deferred (${reason.name}): it could not yet be queued with no stop ahead of it")

/** What [ForegroundPromotion.promote] returns when the run goes on without the foreground (D9, D12, §2): [reason] says why. */
internal class NotPromoted(val reason: ForegroundPromotion.NotPromotedCause) :
    IllegalStateException("the foreground start is not made (${reason.name}): the run goes on without it")

/** True when this outcome of [ForegroundPromotion.promote] is a deferral (the run must not go on as if promoted). */
internal fun Result<Unit>.isDeferredPromotion(): Boolean = exceptionOrNull() is PromotionDeferred
