/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callswitch

import com.baba.callvault.utils.AppLogger
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The `cv-route` thread of one carrier call (design §1a): the ONLY writer of the route state. It ticks once a second and at once on a mode event ([poke]).
 * A poke while a tick runs is kept as one pending wake (latest wins, nothing queues up). A tick that throws is logged and the loop goes on: the call must
 * never lose its route watch to one bad read. [stop] never waits for a tick that is inside a binder call: it flags, wakes and returns (the thread is a
 * daemon and ends at its next check).
 */
class RouteLoop(private val tick: () -> Unit, private val periodMs: Long = TICK_MS, private val onTickFailed: (Throwable) -> Unit = {}) {
    private val wake = ArrayBlockingQueue<Unit>(1)
    private val stopped = AtomicBoolean(false)
    @Volatile private var thread: Thread? = null

    fun start() {
        if (stopped.get() || thread != null) return
        thread = Thread(::loop, THREAD_NAME).apply { isDaemon = true }.also { it.start() }
    }

    fun poke() { wake.offer(Unit) }

    fun stop() {
        stopped.set(true)
        wake.offer(Unit)
    }

    val isStopped: Boolean get() = stopped.get()

    private fun loop() {
        while (!stopped.get()) {
            try {
                wake.poll(periodMs, TimeUnit.MILLISECONDS)
                if (stopped.get()) break
                tick()
            } catch (e: InterruptedException) {
                break
            } catch (t: Throwable) {
                // Throwable on purpose: an Error from a bad read must not end the watch of a call that is still running.
                runCatching { onTickFailed(t) }.onFailure { AppLogger.w("CV:RouteLoop", "tick failure handler failed: ${it.javaClass.simpleName}") }
            }
        }
    }

    companion object {
        const val THREAD_NAME = "cv-route"
        const val TICK_MS = 1_000L
    }
}
