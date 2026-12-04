/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.os.Looper
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WriterLines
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
 * - Lines queue per file ([Lane], round 2 M1): each file has its own bound, so a burst of transport lines can never push out
 *   a call decision. The shared file's lane holds [LINE_QUEUE_MAX]; the decisions file's lane [JOURNAL_QUEUE_MAX], a safety cap
 *   that a call (a few lines) never reaches. A full lane drops the line and counts it; ONE marker per drop run is written into
 *   THAT file, right after the last line queued before the first drop, stamped with the first drop's time:
 *   `(always-on writer: <n> lines dropped, queue full)`.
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

    /** The decisions file's lane (round 2 M1): a last-resort cap; its lines are bounded by calls, a few per call. */
    const val JOURNAL_QUEUE_MAX = 2_048
    const val CRASH_FLUSH_MS = 500L
    const val READ_FLUSH_MS = 2_000L

    /** Writes one line with its event time. Called on `cv-always-on`, or on a thread that [flush]es. */
    fun interface Sink {
        fun write(atMs: Long, line: String)
    }

    /** A queued line: the text a caller built, or a [SafeLine] that is built here, on the writing thread (design §3.1). */
    internal class LineTask(val atMs: Long, val sink: Sink, private val text: String?, private val safe: SafeLine?, val seq: Long) {
        /** Set when the sink handed this line back ([repost]) instead of writing it: it is queued again under the same [seq]. */
        @Volatile internal var handedBack = false
        fun render(): String = safe?.render() ?: text.orEmpty()
    }

    /**
     * One file's queue (round 2 M1): its bound, and its own drop run. Created once per file ([lane]); the bookkeeping is under the
     * lane's own monitor, held for a queue add or poll only (never across a write).
     */
    class Lane internal constructor(val name: String, val max: Int) {
        internal val queue = ConcurrentLinkedQueue<LineTask>()
        internal var depth = 0
        internal var nextSeq = 0L
        internal var dropped = 0
        internal var firstDropAtMs = 0L
        /** The seq of the last line queued before this run's first drop; the marker goes right after it. -1 = no run. */
        internal var markAfterSeq = -1L

        /** Queued lines now, and drops not yet marked, for the header. */
        internal fun counts(): Pair<Int, Int> = synchronized(this) { depth to dropped }
    }

    private val lanes = java.util.concurrent.CopyOnWriteArrayList<Lane>()

    /**
     * The lane of one file, registered for the process's life. The decisions file's lane ([JOURNAL_QUEUE_MAX]) goes first, so a
     * bounded crash flush writes the call decisions before the shared file's lines (#148).
     */
    fun lane(name: String, max: Int): Lane = Lane(name, max).also { if (max == JOURNAL_QUEUE_MAX) lanes.add(0, it) else lanes += it }

    /** The lane of a line posted with no file named (tests, and any caller that has no file of its own). */
    private val defaultLane = lane("default", LINE_QUEUE_MAX)

    private class StateTask(val postedAtNanos: Long, val work: () -> Unit)

    private val states = ConcurrentLinkedQueue<StateTask>()
    private val chores = ConcurrentLinkedQueue<() -> Unit>()
    private val drainLock = ReentrantLock()
    private val scheduled = AtomicBoolean(false)
    private val threadsStarted = AtomicInteger()
    private val restarts = AtomicInteger()
    private val taskFailures = AtomicInteger()

    @Volatile private var restartPending = false

    /** The application context, for the writer thread's crash note; set by every always-on file write. */
    @Volatile internal var crashContext: android.content.Context? = null
    @Volatile private var lastCause: Class<*>? = null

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
            // Round 2 (Kotlin LOW1): a writer death is recorded like any uncaught error, in the always-on crash journal, but never
            // forwarded: it must not end the app, and the executor replaces the thread for the next task.
            setUncaughtExceptionHandler { thread, t ->
                lastCause = t.javaClass
                crashContext?.let { ctx -> runCatching { CrashJournal.record(ctx, thread, t) } }
            }
            if (threadsStarted.getAndIncrement() > 0) {
                restarts.incrementAndGet()
                restartPending = true
            }
        }
    }

    /** [submit] for a [SafeLine] (BabApps #484, F0b). */
    fun submit(atMs: Long, sink: Sink, line: SafeLine, lane: Lane = defaultLane) {
        if (isMainThread()) enqueue(atMs, sink, null, line, lane) else sink.write(atMs, line.render())
    }

    /**
     * Queues [line] in [lane] for `cv-always-on`, with the caller's event time. It is built there, not here, so the caller's thread
     * does no more than add a task. Never blocks on a file; a full lane drops the line and counts it in that lane, whose marker the
     * writer puts into the same file.
     */
    fun post(atMs: Long, sink: Sink, line: SafeLine, lane: Lane = defaultLane) {
        enqueue(atMs, sink, null, line, lane)
    }

    /**
     * Puts text that a [SafeLine] already rendered back on its lane: [AlwaysOnFile] does this when a flush ran out of time on the
     * file's lock. Called from [AlwaysOnFile] only (WriteEntryPointsTest).
     */
    internal fun repost(atMs: Long, sink: Sink, rendered: String, lane: Lane) {
        // Same seq as the line being written (#147), so a drop marker that follows that line still finds it; no cap check, the
        // line already held a place in the lane before this write took it off.
        val current = writing.get()
        if (current == null) {
            enqueue(atMs, sink, rendered, null, lane)
            return
        }
        current.handedBack = true
        synchronized(lane) {
            lane.queue.add(LineTask(atMs, sink, rendered, null, current.seq))
            lane.depth++
        }
        schedule()
    }

    /** The line this thread is writing now, so [repost] can keep its seq. */
    private val writing = ThreadLocal<LineTask?>()

    private fun enqueue(atMs: Long, sink: Sink, text: String?, safe: SafeLine?, lane: Lane) {
        synchronized(lane) {
            if (lane.depth >= lane.max) {
                if (lane.dropped == 0) {
                    lane.firstDropAtMs = atMs
                    lane.markAfterSeq = lane.nextSeq - 1
                }
                lane.dropped++
            } else {
                lane.queue.add(LineTask(atMs, sink, text, safe, lane.nextSeq++))
                lane.depth++
            }
        }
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
        flushDeadline.set(deadline)
        try {
            // States and lines only (round 2 L2): a trim never runs on a reader's thread or on the crashing one.
            while (deadline - System.nanoTime() > 0 && drainOne(withChores = false)) Unit
        } finally {
            flushDeadline.remove()
            drainLock.unlock()
        }
        return !hasQueuedLines()
    }

    /** The deadline of the flush running on this thread (System.nanoTime), or null on `cv-always-on` and off any flush. */
    private val flushDeadline = ThreadLocal<Long>()

    /**
     * Round 2 (Kotlin LOW2): how long a sink called by a flush may still wait for its file lock, in ns; null when no flush is
     * running on this thread (the writer itself waits as long as it takes). Zero or less: give up now.
     */
    internal fun flushNanosLeft(): Long? = flushDeadline.get()?.let { it - System.nanoTime() }

    /** The crash handler's flush (review R2-M4): bounded to [CRASH_FLUSH_MS]. */
    fun flushSync(timeoutMs: Long = CRASH_FLUSH_MS): Boolean = runCatching { flush(timeoutMs) }.getOrDefault(false)

    /**
     * The report header's line: restarts, both queue depths, the age of the oldest queued state write, the lines dropped and not
     * yet marked, and the tasks that threw.
     */
    fun headerLine(): String {
        val oldest = states.peek()?.let { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - it.postedAtNanos) }
        val perLane = lanes.filter { it !== defaultLane || it.counts().first + it.counts().second > 0 }.joinToString(" ") { l ->
            val (depth, dropped) = l.counts()
            "${l.name}:queued=$depth,droppedNotYetMarked=$dropped"
        }
        return "Always-on writer: restarts=${restarts.get()} lineQueue=${lanes.sumOf { it.counts().first }} stateQueue=${states.size} " +
            "oldestStateAgeMs=${oldest ?: "none"} taskFailures=${taskFailures.get()} lanes=[$perLane]"
    }

    /** Tests: writes everything queued now (a test that reads a file right after a main-thread write). */
    fun drainForTest() {
        flush(DRAIN_FOR_TEST_MS)
    }

    /**
     * Tests: waits until no drain task is scheduled or running. With [holdForTest] set first, a task that is still on its way (it
     * passed the hold check, or waits on the drain lock a flush holds) is waited out, and every later one ends at once.
     */
    internal fun awaitIdleForTest(timeoutMs: Long = DRAIN_FOR_TEST_MS) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (scheduled.get() && System.nanoTime() < deadline) Thread.sleep(1)
    }

    /** Tests: forgets the queues and counters (the thread stays). */
    internal fun resetForTest() {
        flush(DRAIN_FOR_TEST_MS)
        holdForTest = true
        awaitIdleForTest()
        lanes.forEach { l ->
            synchronized(l) {
                l.queue.clear()
                l.depth = 0
                l.dropped = 0
                l.markAfterSeq = -1L
            }
        }
        states.clear()
        chores.clear()
        restartPending = false
        taskFailures.set(0)
        killNextDrainForTest = false
        holdForTest = false
        isMainThread = { runCatching { Looper.getMainLooper()?.isCurrentThread == true }.getOrDefault(false) }
    }

    internal val restartCount: Int get() = restarts.get()

    private const val DRAIN_FOR_TEST_MS = 10_000L

    private fun hasQueuedWork(): Boolean = hasQueuedLines() || chores.isNotEmpty()

    private fun hasQueuedLines(): Boolean = states.isNotEmpty() || lanes.any { it.queue.isNotEmpty() }

    private fun schedule() {
        if (!scheduled.compareAndSet(false, true)) return
        try {
            executor.execute(drainTask)
        } catch (t: Throwable) {
            // Never rejected in practice (the executor is never shut down); the next post tries again. Counted and said once
            // (round 2 L6): queued lines then wait for that next post.
            scheduled.set(false)
            noteFailure("schedule", t)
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
                val more = try { drainOne(withChores = true) } finally { drainLock.unlock() }
                if (!more) break
            }
        } catch (t: Throwable) {
            // Outside every task's catch: the thread ends here and the executor starts another for the next task.
            lastCause = t.javaClass
            throw t
        } finally {
            scheduled.set(false)
            if (hasQueuedWork() && !holdForTest) schedule()
        }
    }

    /**
     * One task, state writes first, then lines, then (on `cv-always-on` only, [withChores]) chores. False when there was nothing to
     * do. Under [drainLock].
     */
    private fun drainOne(withChores: Boolean): Boolean {
        states.poll()?.let { task ->
            runTask { task.work() }
            return true
        }
        for (lane in lanes) {
            val task = synchronized(lane) { lane.queue.poll()?.also { lane.depth-- } } ?: continue
            writeLine(lane, task)
            return true
        }
        if (!withChores) return false
        val chore = chores.poll() ?: return false
        runTask(chore)
        return true
    }

    private fun writeLine(lane: Lane, task: LineTask) {
        if (restartPending) {
            restartPending = false
            runTask { task.sink.write(task.atMs, restartedLine().render()) }
        }
        writing.set(task)
        try {
            runTask { task.sink.write(task.atMs, task.render()) }
        } finally {
            writing.remove()
        }
        // This lane's drop run, marked in its own file after the last line queued before it, at the first drop's time. A line
        // handed back is not written yet: the marker waits for its next turn (#147).
        val mark = synchronized(lane) {
            if (!task.handedBack && lane.dropped > 0 && task.seq == lane.markAfterSeq) {
                (lane.dropped to lane.firstDropAtMs).also {
                    lane.dropped = 0
                    lane.markAfterSeq = -1L
                }
            } else {
                null
            }
        }
        if (mark != null) runTask { task.sink.write(mark.second, SafeLine.of(WriterLines.WRITER_DROPPED, Arg.count(mark.first)).render()) }
    }

    /** The first line after a restart: how many, and the class of the error that ended the thread (a class name, never its message). */
    private fun restartedLine(): SafeLine {
        val cause = lastCause
        return if (cause == null) SafeLine.of(WriterLines.WRITER_RESTARTED_UNKNOWN, Arg.count(restarts.get()))
        else SafeLine.of(WriterLines.WRITER_RESTARTED, Arg.count(restarts.get()), Arg.cls(cause.kotlin))
    }

    /** One task's own catch (review R2-M5): counted, and its class said in the debug log; the thread goes on. */
    private inline fun runTask(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            noteFailure("task", t)
        }
    }

    private val failureKindsLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Round 2 (L6, Kotlin LOW3): a failure the writer or a file could not act on (a task that threw, a schedule refused, an append
     * that failed): counted in [taskFailures], which the report header prints, and said in the debug log once per kind.
     */
    internal fun noteFailure(kind: String, t: Throwable) {
        taskFailures.incrementAndGet()
        if (failureKindsLogged.add(kind)) {
            runCatching { com.baba.callvault.utils.AppLogger.w(TAG, "always-on writer: $kind failed: ${t.javaClass.simpleName} (counted from now on)") }
        }
    }

    internal val taskFailureCount: Int get() = taskFailures.get()

    private const val TAG = "CV:AlwaysOnWriter"

    /** The thread death [killNextDrainForTest] stands for. */
    private class WriterKilledForTest : Error()
}
