/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.os.Looper
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * The one writer thread of the always-on files (G12-A1, design W3-G12 §2.1, BabApps #442): `cv-always-on`.
 *
 * Why: CallSessionManager writes always-on lines on the main thread at a call's start and end, and every write waited on the
 * file lock, including during a halving started on another thread (review M5). Now a write made on the main thread is
 * [post]ed with the caller's own event time and written here; a write made off main is written at once, as before ([submit]).
 * No main-thread caller ever waits on an always-on file lock.
 *
 * A pure transport: it never formats, cleans or builds a line. The sink a line is posted with does that, on this thread.
 *
 * - The line queue is bounded at [LINE_QUEUE_MAX]. A full queue drops the line and counts it; the next written line is preceded
 *   by `(always-on writer: <n> lines dropped, queue full)`.
 * - The state queue `cv-state` ([postState]) is unbounded and served first: durable state writes (A2's settings history, C's
 *   notice runs) are never dropped (review M2). A few writes per call at most.
 * - Chores ([postChore]): the trims of the files, run only here, after the queued lines.
 * - Every task runs in its own catch; one bad task never ends the thread (review R2-M5). If the thread dies anyway, the executor
 *   starts a new one for the next task, and its first line is `always-on writer restarted (<n> since start, cause <Class>)`.
 * - [flush] drains both queues on the calling thread, bounded, under the one drain lock the writer also takes per task, so two
 *   consumers never write out of order or twice (R3-L3). The crash handler calls it with [CRASH_FLUSH_MS]; every reader of an
 *   always-on file calls it with [READ_FLUSH_MS] before reading.
 * - A process killed with lines queued (SIGKILL, an OEM kill) loses them: a residual of a few ms (design §2.1).
 */
object AlwaysOnWriter {

    const val THREAD_NAME = "cv-always-on"
    const val LINE_QUEUE_MAX = 512
    const val CRASH_FLUSH_MS = 500L
    const val READ_FLUSH_MS = 2_000L

    /** Writes one line with its event time. Called on `cv-always-on`, or on a thread that [flush]es. */
    fun interface Sink {
        fun write(atMs: Long, line: String)
    }

    private class LineTask(val atMs: Long, val sink: Sink, val line: String)

    private class StateTask(val postedAtNanos: Long, val work: () -> Unit)

    private val lines = ConcurrentLinkedQueue<LineTask>()
    private val lineDepth = AtomicInteger()
    private val states = ConcurrentLinkedQueue<StateTask>()
    private val chores = ConcurrentLinkedQueue<() -> Unit>()
    private val dropped = AtomicInteger()
    private val drainLock = ReentrantLock()
    private val scheduled = AtomicBoolean(false)
    private val threadsStarted = AtomicInteger()
    private val restarts = AtomicInteger()
    private val taskFailures = AtomicInteger()

    @Volatile private var restartPending = false
    @Volatile private var lastCause = "unknown"

    /**
     * Whether the calling thread is the main looper. Injectable, so a plain JVM test needs no Looper; a missing or stubbed
     * Looper reads as off main (written at once, as before).
     */
    @Volatile internal var isMainThread: () -> Boolean = { runCatching { Looper.getMainLooper()?.isCurrentThread == true }.getOrDefault(false) }

    /** Test hook: the next drain throws an [Error] outside every task's catch, as a thread death would. */
    @Volatile internal var killNextDrainForTest = false

    /** Test hook: `cv-always-on` leaves the queues alone, so a test can see what only a [flush] writes (the crash flush). */
    @Volatile internal var holdForTest = false

    /** Owned by this object for the process's life (threading-policy.md): the always-on files' only writer thread. */
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, THREAD_NAME).apply {
            isDaemon = true
            setUncaughtExceptionHandler { _, t -> lastCause = t.javaClass.simpleName }
            if (threadsStarted.getAndIncrement() > 0) {
                restarts.incrementAndGet()
                restartPending = true
            }
        }
    }

    /** The one decision point: on the main thread the line is posted with [atMs]; off main it is written at once. */
    fun submit(atMs: Long, sink: Sink, line: String) {
        if (isMainThread()) post(atMs, sink, line) else sink.write(atMs, line)
    }

    /** Queues [line] for `cv-always-on`, with the caller's event time. Never blocks; a full queue drops and counts it. */
    fun post(atMs: Long, sink: Sink, line: String) {
        if (lineDepth.incrementAndGet() > LINE_QUEUE_MAX) {
            lineDepth.decrementAndGet()
            dropped.incrementAndGet()
            schedule()
            return
        }
        lines.add(LineTask(atMs, sink, line))
        schedule()
    }

    /**
     * `cv-state`: a durable state write (a prefs commit) run on `cv-always-on` before any queued line. Never dropped. The API
     * A2 and C build on; [work] must not post back into this queue and wait for it.
     */
    fun postState(work: () -> Unit) {
        states.add(StateTask(System.nanoTime(), work))
        schedule()
    }

    /** A file's trim, run here after the queued lines; never on a caller's thread. */
    internal fun postChore(work: () -> Unit) {
        chores.add(work)
        schedule()
    }

    /**
     * Writes everything queued, on the calling thread, for at most [timeoutMs]. A task the writer is running finishes there
     * first. True when both queues were left empty. Never throws.
     */
    fun flush(timeoutMs: Long = READ_FLUSH_MS): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val locked = try {
            drainLock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!locked) return false
        try {
            while (deadline - System.nanoTime() > 0 && drainOne()) Unit
        } finally {
            drainLock.unlock()
        }
        return !hasQueuedWork()
    }

    /** The crash handler's flush (review R2-M4): bounded to [CRASH_FLUSH_MS]. */
    fun flushSync(timeoutMs: Long = CRASH_FLUSH_MS): Boolean = runCatching { flush(timeoutMs) }.getOrDefault(false)

    /**
     * The report header's line: restarts, both queue depths, the age of the oldest queued state write, the lines dropped and not
     * yet marked, and the tasks that threw.
     */
    fun headerLine(): String {
        val oldest = states.peek()?.let { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - it.postedAtNanos) }
        return "Always-on writer: restarts=${restarts.get()} lineQueue=${lineDepth.get()} stateQueue=${states.size} " +
            "oldestStateAgeMs=${oldest ?: "none"} droppedNotYetMarked=${dropped.get()} taskFailures=${taskFailures.get()}"
    }

    /** Tests: writes everything queued now (a test that reads a file right after a main-thread write). */
    fun drainForTest() {
        flush(DRAIN_FOR_TEST_MS)
    }

    /** Tests: forgets the queues and counters (the thread stays). */
    internal fun resetForTest() {
        flush(DRAIN_FOR_TEST_MS)
        lines.clear()
        lineDepth.set(0)
        states.clear()
        chores.clear()
        dropped.set(0)
        restartPending = false
        taskFailures.set(0)
        killNextDrainForTest = false
        holdForTest = false
        isMainThread = { runCatching { Looper.getMainLooper()?.isCurrentThread == true }.getOrDefault(false) }
    }

    internal val restartCount: Int get() = restarts.get()

    private const val DRAIN_FOR_TEST_MS = 10_000L

    private fun hasQueuedWork(): Boolean = states.isNotEmpty() || lines.isNotEmpty() || chores.isNotEmpty()

    private fun schedule() {
        if (!scheduled.compareAndSet(false, true)) return
        try {
            executor.execute(drainTask)
        } catch (t: Throwable) {
            // Never rejected in practice (the executor is never shut down); the next post tries again.
            scheduled.set(false)
        }
    }

    private val drainTask = Runnable {
        try {
            if (killNextDrainForTest) {
                killNextDrainForTest = false
                throw WriterKilledForTest()
            }
            while (!holdForTest) {
                drainLock.lock()
                val more = try { drainOne() } finally { drainLock.unlock() }
                if (!more) break
            }
        } catch (t: Throwable) {
            // Outside every task's catch: the thread ends here and the executor starts another for the next task.
            lastCause = t.javaClass.simpleName
            throw t
        } finally {
            scheduled.set(false)
            if (hasQueuedWork() && !holdForTest) schedule()
        }
    }

    /** One task, state writes first, then lines, then chores. False when there was nothing to do. Under [drainLock]. */
    private fun drainOne(): Boolean {
        states.poll()?.let { task ->
            runTask { task.work() }
            return true
        }
        lines.poll()?.let { task ->
            lineDepth.decrementAndGet()
            writeLine(task)
            return true
        }
        val chore = chores.poll() ?: return false
        runTask(chore)
        return true
    }

    private fun writeLine(task: LineTask) {
        if (restartPending) {
            restartPending = false
            runTask { task.sink.write(task.atMs, "always-on writer restarted (${restarts.get()} since start, cause $lastCause)") }
        }
        val gone = dropped.getAndSet(0)
        if (gone > 0) runTask { task.sink.write(task.atMs, "(always-on writer: $gone lines dropped, queue full)") }
        runTask { task.sink.write(task.atMs, task.line) }
    }

    /** One task's own catch (review R2-M5): counted, and its class said in the debug log; the thread goes on. */
    private inline fun runTask(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            taskFailures.incrementAndGet()
            runCatching { com.baba.callvault.utils.AppLogger.w(TAG, "always-on writer: a task threw ${t.javaClass.simpleName}") }
        }
    }

    private const val TAG = "CV:AlwaysOnWriter"

    /** The thread death [killNextDrainForTest] stands for. */
    private class WriterKilledForTest : Error()
}
