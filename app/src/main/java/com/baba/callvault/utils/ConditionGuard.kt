/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import androidx.work.ListenableWorker
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.ConditionLines
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** The workers that hold their own conditions; the first argument of every [ConditionLines] line. */
enum class ConditionWorker { TRANSCRIPTION, SYNC, CATCHUP }

/** A run's body was cancelled because [which] was lost (r2 §3.6). Only [ConditionGuard.run] maps it to a return. */
class ConditionLost(val which: ConditionNeed) : CancellationException("run condition lost: $which")

/** What the re-hold asks for: the loss, and the damper's count and delay for the held run's trigger (r2 §3.5, §3.8). */
data class ReholdRequest(val which: ConditionNeed, val atStart: Boolean, val shortLosses: Int, val delayMs: Long)

/** Set by the re-hold the moment its enqueue call returned: a timeout after that leaves the enqueue standing (r2 §3.5). */
class ReholdProgress {
    @Volatile
    var enqueued: Boolean = false
        private set

    fun markEnqueued() {
        enqueued = true
    }
}

/** The re-hold itself (r2 §3.5 checks and the `TriggeredWork` enqueue), run under the worker's lock. */
fun interface ConditionRehold {
    suspend fun underLock(request: ReholdRequest, progress: ReholdProgress): ListenableWorker.Result
}

/**
 * One run's condition guard (BabApps #597, design r2 §3.1-§3.8, delta C17). A run that goes foreground has no WorkManager
 * constraint; this holds its conditions instead.
 *
 * - [start] registers the sources first, then reads once, and returns the first need that is not met (the run then re-holds
 *   without going foreground) or null (the guard is armed).
 * - A loss latches once: [lost] is set, the body inside [run] is cancelled with [ConditionLost], and RUN_CONDITION_LOST is written.
 * - [rehold] takes the worker's lock with ONE 10 s timeout over the lock and everything under it.
 * - [close] unregisters each source on its own and stops the timers; call it in the run's outermost `finally`.
 *
 * Events come on any thread (main for the receiver, the connectivity thread for the callback, the guard's own timers): each is
 * one compare-and-set of an immutable [ConditionState], so no lock is held. The loss line is written on [timers], off the
 * receiver's main thread; every other line is written by the run's own coroutine.
 *
 * [timers] is the run's own scope (or any scope that outlives the run): the guard runs its timers in a child job of it, and
 * [close] ends that job, so a caller's `coroutineScope { }` can return once the guard is closed.
 */
class ConditionGuard(
    private val worker: ConditionWorker,
    private val needs: RunNeeds,
    private val sources: ConditionSources,
    private val journal: (SafeLine) -> Unit,
    timers: CoroutineScope,
    private val elapsed: () -> Long,
    private val wall: () -> Long,
    private val firedAtWall: Long? = null,
    private val carriedShortLosses: Int = 0,
) {
    /** A child of the caller's [timers] job (its owner): cancelled with it, ended by [close]; one failed timer never cancels another. */
    private val job = SupervisorJob(timers.coroutineContext[Job])
    private val scope = timers + job
    private val state = AtomicReference(RunConditions.initial(needs))
    private val graceTimer = AtomicReference<Job?>(null)
    private val pollJob = AtomicReference<Job?>(null)
    private val startedAt = elapsed()

    @Volatile
    private var registration: ConditionRegistration? = null

    @Volatile
    private var body: Job? = null

    @Volatile
    private var unmetAtStart: ConditionNeed? = null

    @Volatile
    private var closed = false

    /** The latched loss, or null; the body's isStopped equivalent (r2 §3.7). */
    @Volatile
    var lost: ConditionNeed? = null
        private set

    fun start(): ConditionNeed? {
        if (needs.isEmpty) return null.also { onEvent(ConditionEvent.Arm) }
        val reg = sources.register(needs, ::onEvent)
        registration = reg
        reg.failed.forEach { (source, e) -> writeNow(SafeLine.of(ConditionLines.RUN_CONDITION_POLLING, Arg.code(worker), Arg.code(source), Arg.failure(e))) }
        val first = ConditionReads.toEvent(needs, sources.read(needs), firedAtWall, wall(), isStart = true)
        first.unread.forEach { need ->
            val met = first.event.met[need] ?: (first.event.net == NetRead.Unreadable)
            writeNow(SafeLine.of(ConditionLines.RUN_CONDITION_UNREAD, Arg.code(worker), Arg.code(need), Arg.flag(met)))
        }
        onEvent(first.event)
        val pollBattery = first.unread.any { it == ConditionNeed.CHARGING || it == ConditionNeed.BATTERY_NOT_LOW }
        if (reg.failed.isNotEmpty() || pollBattery) poll(reg.failed.keys, pollBattery)
        val unmet = RunConditions.unmetAtStart(state.get())
        unmetAtStart = unmet
        if (unmet == null) onEvent(ConditionEvent.Arm)
        return unmet
    }

    /** One event from any source. */
    fun onEvent(event: ConditionEvent) {
        if (closed) return
        val (before, after) = swap(event)
        if (before.lost == null && after.lost != null) onLost(after)
        val deadline = RunConditions.graceDeadline(after)
        if (deadline != null && deadline != RunConditions.graceDeadline(before)) scheduleTick(deadline)
    }

    /**
     * Runs [block] as a child that a loss cancels with [ConditionLost]. Returns its value, or null when the condition was lost.
     * The worker's own cancellation always propagates (`ensureActive`), never mapped to a return (r2 §3.6).
     */
    suspend fun <T> run(block: suspend CoroutineScope.() -> T): T? = try {
        coroutineScope {
            val child = async { block() }
            body = child
            lost?.let { child.cancel(ConditionLost(it)) }
            child.await()
        }
    } catch (e: CancellationException) {
        // The worker itself stopped (WorkManager's stop, a timeout): that is never a condition loss, even with one latched.
        currentCoroutineContext().ensureActive()
        if (lost == null) throw e
        null
    } finally {
        body = null
    }

    /**
     * Holds the run again after a loss or an unmet start: the worker's [order] lock and [step] under ONE [REHOLD_TIMEOUT_MS]
     * bound (r2 §3.5). A timeout or a throw before the enqueue is `retry()` on the run's back-off, with its line; after the
     * enqueue the re-hold stands and the run ends `success()`.
     */
    suspend fun rehold(order: Mutex, step: ConditionRehold): ListenableWorker.Result {
        // A worker already stopped re-holds nothing and writes nothing (r2 §3.6).
        currentCoroutineContext().ensureActive()
        val which = checkNotNull(lost ?: unmetAtStart) { "rehold without a loss or an unmet start" }
        val atStart = lost == null
        val ranMs = if (atStart) 0L else (state.get().lostAt ?: elapsed()) - startedAt
        val shortLosses = ConditionDamper.next(carriedShortLosses, ranMs)
        val request = ReholdRequest(which, atStart, shortLosses, ConditionDamper.delayMs(shortLosses))
        if (atStart) writeNow(SafeLine.of(ConditionLines.RUN_CONDITION_UNMET_AT_START, Arg.code(worker), Arg.code(which)))
        val progress = ReholdProgress()
        val result = try {
            withTimeoutOrNull(REHOLD_TIMEOUT_MS) { order.withLock { step.underLock(request, progress) } }
        } catch (e: CancellationException) {
            // The worker's own stop propagates; any other (a nested timeout, a cancelled future) is a failure like any other: a run
            // that ended in it would be FAILED with the re-hold just appended behind it (r1 review M2).
            currentCoroutineContext().ensureActive()
            return failed(which, progress, e)
        } catch (e: Exception) {
            return failed(which, progress, e)
        }
        if (result != null) return result
        if (progress.enqueued) return unfinished(which, TimeoutException("${REHOLD_TIMEOUT_MS / 1000} s"))
        writeNow(SafeLine.of(ConditionLines.RUN_CONDITION_REHOLD_TIMED_OUT, Arg.code(worker), Arg.code(which), Arg.seconds(REHOLD_TIMEOUT_MS / 1000)))
        return ListenableWorker.Result.retry()
    }

    /** Before the enqueue a failure is a told `retry()`; after it the enqueue stands (r2 §3.5). */
    private fun failed(which: ConditionNeed, progress: ReholdProgress, e: Exception): ListenableWorker.Result {
        if (progress.enqueued) return unfinished(which, e)
        writeNow(SafeLine.of(ConditionLines.RUN_CONDITION_REHOLD_FAILED, Arg.code(worker), Arg.code(which), Arg.failure(e)))
        return ListenableWorker.Result.retry()
    }

    /** The enqueue stands: every exit after it is `success()`, and what did not finish after it is told (r2 §3.5). */
    private fun unfinished(which: ConditionNeed, why: Throwable): ListenableWorker.Result {
        writeNow(SafeLine.of(ConditionLines.RUN_CONDITION_REHOLD_UNFINISHED, Arg.code(worker), Arg.code(which), Arg.failure(why)))
        return ListenableWorker.Result.success()
    }

    /**
     * Unregisters each source on its own, stops the timers, then ends the guard's job: it completes once a loss line queued just
     * before is written, so the caller's scope can complete. Later events are ignored. Safe to call more than once.
     */
    fun close() {
        closed = true
        val reg = registration
        registration = null
        reg?.close()?.forEach { (source, e) ->
            // Not registered (IllegalArgumentException) leaves nothing behind; any other failure may leave the watch (r1 review L1).
            val line = if (e is IllegalArgumentException) {
                SafeLine.of(ConditionLines.RUN_CONDITION_UNREGISTER_NOT_REGISTERED, Arg.code(worker), Arg.code(source), Arg.failure(e))
            } else {
                SafeLine.of(ConditionLines.RUN_CONDITION_UNREGISTER_FAILED, Arg.code(worker), Arg.code(source), Arg.failure(e))
            }
            writeNow(line)
        }
        graceTimer.getAndSet(null)?.cancel()
        pollJob.getAndSet(null)?.cancel()
        job.complete()
    }

    private fun swap(event: ConditionEvent): Pair<ConditionState, ConditionState> {
        while (true) {
            val before = state.get()
            val after = RunConditions.reduce(before, event, elapsed())
            if (state.compareAndSet(before, after)) return before to after
        }
    }

    private fun onLost(after: ConditionState) {
        val which = after.lost ?: return
        lost = which
        body?.cancel(ConditionLost(which))
        val ranSeconds = ((after.lostAt ?: startedAt) - startedAt) / 1000
        val line = SafeLine.of(ConditionLines.RUN_CONDITION_LOST, Arg.code(worker), Arg.code(which), Arg.seconds(ranSeconds))
        scope.launch { writeNow(line) }
    }

    private fun scheduleTick(deadline: Long) {
        if (closed) return
        val next = scope.launch {
            delay((deadline - elapsed()).coerceAtLeast(0L))
            onEvent(ConditionEvent.Tick)
        }
        graceTimer.getAndSet(next)?.cancel()
    }

    /**
     * The 10 s fallback (r2 §3.2 item 3, §3.3): a failed registration is read for the rest of the run; an unreadable battery is read
     * until the sticky intent can be read. A read is applied only where no event came, so it never overrides one.
     */
    private fun poll(failedSources: Set<ConditionSource>, untilBatteryReadable: Boolean) {
        val job = scope.launch {
            var battery = untilBatteryReadable
            while (isActive && !closed && (battery || failedSources.isNotEmpty())) {
                delay(POLL_MS)
                val polled = pollNeeds(failedSources, battery)
                val read = sources.read(polled)
                if (read.battery != null) battery = false
                onEvent(ConditionReads.toEvent(polled, read, firedAtWall, wall(), isStart = false).event)
            }
        }
        pollJob.getAndSet(job)?.cancel()
    }

    /** Only what the poll stands in for: the needs of a failed source, and the battery while it is unreadable. */
    private fun pollNeeds(failedSources: Set<ConditionSource>, battery: Boolean): RunNeeds = RunNeeds(
        needs.needs.filterTo(mutableSetOf()) { need ->
            val source = if (need.isNetwork) ConditionSource.NETWORK else ConditionSource.BROADCASTS
            source in failedSources || (battery && (need == ConditionNeed.CHARGING || need == ConditionNeed.BATTERY_NOT_LOW))
        },
    )

    /** One journal line; a journal that throws never affects the run (the debug log keeps why). */
    private fun writeNow(line: SafeLine) {
        try {
            journal(line)
        } catch (e: RuntimeException) {
            AppLogger.w(TAG, "condition line not written: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "CV:ConditionGuard"

        /** One bound over the re-hold lock and everything under it (r2 §3.5): a slow WorkManager cannot hold a Stop longer. */
        const val REHOLD_TIMEOUT_MS = 10_000L

        /** The fallback read's period (r2 §3.3): 📐 at most 360 reads an hour of an affected run. */
        const val POLL_MS = 10_000L
    }
}
