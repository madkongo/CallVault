/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.os.Handler
import android.os.HandlerThread

/**
 * The one thread an app call's start work runs on (G03-A, BabApps #255 / #433 §2.5): the identity reads, the skip
 * confirmation, the Ask-me decision, the start itself, the caller lookup and ignore check after the capture opens, and the
 * identity job. Nothing about a call start runs on the main thread or holds the coordinator's lock while it reads.
 *
 * Owned by [VoipCallDetector]: created in its start(), quit in its stop(). After [destroy] (the keep-alive service's
 * onDestroy) it is never created again, so no posted work outlives its owner (checklist 9). One thread, so every piece of
 * per-call start state it holds is confined to it.
 */
internal class VoipStartWorker(private val threadName: String = "cv-voip-start") : VoipStartRun.Scheduler {

    @Volatile private var thread: HandlerThread? = null
    @Volatile private var handler: Handler? = null
    @Volatile private var destroyed = false

    /** Starts the thread unless it runs or the owner is gone. Main thread only. */
    @Synchronized
    fun start() {
        if (destroyed || thread != null) return
        val t = HandlerThread(threadName).also { it.start() }
        thread = t
        handler = Handler(t.looper)
    }

    /** Quits the thread; queued work is dropped. A later [start] makes a fresh one unless [destroy] was called. */
    @Synchronized
    fun stop() {
        generation.incrementAndGet()
        wrappers.clear()
        handler?.removeCallbacksAndMessages(null)
        handler = null
        thread?.quitSafely()
        thread = null
    }

    /** The owner is gone for good: stops, and refuses any later [start]. */
    @Synchronized
    fun destroy() {
        destroyed = true
        stop()
    }

    /** False when the worker is not running (stopped, destroyed): the caller logs and drops the work. */
    override fun post(work: Runnable): Boolean = handler?.post(work) ?: false

    override fun postDelayed(work: Runnable, delayMs: Long): Boolean = handler?.postDelayed(work, delayMs) ?: false

    override fun remove(work: Runnable) { handler?.removeCallbacks(work) }

    val isRunning: Boolean get() = handler != null

    fun isWorkerThread(): Boolean = thread?.let { it == Thread.currentThread() } ?: false

    /** Bumped at every stop: a run created before it posts nothing onto the next thread (non-blocking fence, L2). */
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)

    /** A scheduler for one run, bound to the current generation: after a stop/start it posts nothing. */
    fun fenced(): VoipStartRun.Scheduler {
        val bound = generation.get()
        return object : VoipStartRun.Scheduler {
            override fun post(work: Runnable): Boolean = generation.get() == bound && this@VoipStartWorker.post(wrapped(work, bound))
            override fun postDelayed(work: Runnable, delayMs: Long): Boolean =
                generation.get() == bound && this@VoipStartWorker.postDelayed(wrapped(work, bound), delayMs)
            override fun remove(work: Runnable) { unwrap(work)?.let { this@VoipStartWorker.remove(it) } }
        }
    }

    /** The wrappers posted for a run's runnables, so its remove() takes the right one. */
    private val wrappers = java.util.Collections.synchronizedMap(java.util.IdentityHashMap<Runnable, Runnable>())
    /** The posted wrapper drops its own map entry when it runs, so nothing accumulates over a long call (Kotlin LOW). */
    private fun wrapped(work: Runnable, bound: Int): Runnable {
        lateinit var w: Runnable
        w = Runnable {
            synchronized(wrappers) { if (wrappers[work] === w) wrappers.remove(work) }
            if (generation.get() == bound) work.run()
        }
        wrappers[work] = w
        return w
    }
    private fun unwrap(work: Runnable): Runnable? = wrappers.remove(work)

    internal fun wrapperCountForTest(): Int = wrappers.size

    internal fun looperForTest(): android.os.Looper? = thread?.looper
}
