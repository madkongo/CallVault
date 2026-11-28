/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** How a [BoundedCall] ended. Told apart on purpose: a timeout, a throw and an empty answer are three different facts. */
sealed class BoundedResult<out T> {
    data class Done<T>(val value: T) : BoundedResult<T>()

    /** The work finished and had nothing to give. */
    object NoValue : BoundedResult<Nothing>()

    /** The caller gave up (the cap passed, or the caller was interrupted). The work may still be running. */
    object TimedOut : BoundedResult<Nothing>()

    /** An earlier call of the same name is still running, so this one was not started. */
    object Busy : BoundedResult<Nothing>()

    data class Threw(val error: Throwable) : BoundedResult<Nothing>()
}

/**
 * A blocking call (a binder transaction, a shell round trip) with a deadline that really bounds (BabApps #407): the work
 * runs on its own daemon thread, the caller waits at most `capMs`, and on giving up the caller closes what the work holds
 * and interrupts it. A timed-out binder call cannot be cancelled, so ONE call per name may be in flight: while a hung one is
 * still running the next returns [BoundedResult.Busy] at once instead of piling up another stuck thread. Every throwable and
 * every give-up is reported through `log` (the callers pass the always-on log).
 * The worst case a caller waits is `queueMs` for the slot plus `capMs` for the work.
 * One of the "blocking reader with a timeout and a join" threads of docs/dev-notes/threading-policy.md (2).
 */
internal object BoundedCall {

    private val inFlight = ConcurrentHashMap<String, Boolean>()
    private val busyLoggedAt = ConcurrentHashMap<String, Long>()

    /** A skipped call is said once, then again only after this long: a hung call would otherwise fill the log. */
    private const val BUSY_QUIET_MS = 10 * 60 * 1000L
    private const val QUEUE_POLL_MS = 20L

    fun forgetForTest() { inFlight.clear(); busyLoggedAt.clear() }

    /** Whether a call of [name] is still running (a timed-out one keeps its slot until it returns): G16 round 2, the write slot. */
    fun isRunning(name: String): Boolean = inFlight.containsKey(name)

    /** How many calls whose name starts with [prefix] are still running (round 3: G16's cap on abandoned provider calls). */
    fun runningCount(prefix: String): Int = inFlight.keys.count { it.startsWith(prefix) }

    private fun takeSlot(name: String, queueMs: Long): Boolean {
        val deadline = System.nanoTime() + queueMs * 1_000_000L
        while (inFlight.putIfAbsent(name, true) != null) {
            if (System.nanoTime() >= deadline) return false
            try { Thread.sleep(QUEUE_POLL_MS) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false }
        }
        return true
    }

    @LegacyAlwaysOnLine
    fun <T : Any> run(
        name: String,
        capMs: Long,
        log: (String) -> Unit = {},
        onTimeout: () -> Unit = {},
        queueMs: Long = 0L,
        work: () -> T?,
    ): BoundedResult<T> {
        if (!takeSlot(name, queueMs)) {
            val now = System.currentTimeMillis()
            val last = busyLoggedAt[name]
            if (last == null || now - last >= BUSY_QUIET_MS) {
                busyLoggedAt[name] = now
                log("$name: the previous call is still running; this one was not started")
            }
            return BoundedResult.Busy
        }
        val result = AtomicReference<BoundedResult<T>?>(null)
        val worker = Thread {
            try {
                val value = work()
                result.set(if (value == null) BoundedResult.NoValue else BoundedResult.Done(value))
            } catch (t: Throwable) {
                result.set(BoundedResult.Threw(t))
                runCatching { log("$name threw ${com.baba.callvault.system.diagnostics.CallEndLog.describe(t)}") }
            } finally {
                inFlight.remove(name)
                busyLoggedAt.remove(name) // round 3 (Kotlin L4): per-publish names would otherwise grow the map for ever
            }
        }.apply { isDaemon = true; this.name = name }
        try {
            worker.start()
        } catch (t: Throwable) {
            inFlight.remove(name)
            runCatching { log("$name could not start a thread: ${com.baba.callvault.system.diagnostics.CallEndLog.describe(t)}") }
            return BoundedResult.Threw(t)
        }
        try {
            worker.join(capMs)
        } catch (e: InterruptedException) {
            runCatching(onTimeout)
            worker.interrupt()
            Thread.currentThread().interrupt() // not swallowed: the caller's own cancellation still stands
            runCatching { log("$name: the caller was interrupted while waiting; gave up") }
            return BoundedResult.TimedOut
        }
        if (worker.isAlive) {
            runCatching(onTimeout)
            worker.interrupt()
            runCatching { log("$name did not finish in $capMs ms; gave up (the work may be hung)") }
            return BoundedResult.TimedOut
        }
        return result.get() ?: BoundedResult.NoValue
    }

    /**
     * Like [run], for work that opens something that must be closed (a shell stream). It is closed exactly once: by the
     * work when it ends, by the caller when it gives up, or, when it only opens after the caller gave up, right then.
     */
    @LegacyAlwaysOnLine
    fun <R : AutoCloseable, T : Any> runWithResource(
        name: String,
        capMs: Long,
        log: (String) -> Unit = {},
        open: () -> R,
        use: (R) -> T?,
    ): BoundedResult<T> {
        val held = AtomicReference<R?>(null)
        val gaveUp = AtomicBoolean(false)
        // Whoever takes it closes it; nobody else can.
        fun closeIfHeld() {
            val resource = held.getAndSet(null) ?: return
            runCatching { resource.close() }
        }
        return run(name, capMs, log, onTimeout = { gaveUp.set(true); closeIfHeld() }) {
            val resource = open()
            held.set(resource)
            if (gaveUp.get()) {
                closeIfHeld()
                null
            } else {
                try {
                    use(resource)
                } finally {
                    closeIfHeld()
                }
            }
        }
    }
}
