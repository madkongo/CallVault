/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines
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

    /** The key a call is held under: the name's text, plus the caller's [slot] when one call per name is not enough (never said in a line). */
    private fun keyOf(name: BoundedName, slot: String?): String = if (slot == null) name.key else "${name.key}:$slot"

    /** Whether a call of [name] (in [slot]) is still running (a timed-out one keeps its slot until it returns): G16 round 2, the write slot. */
    fun isRunning(name: BoundedName, slot: String? = null): Boolean = inFlight.containsKey(keyOf(name, slot))

    /** How many calls of [name], in any slot, are still running (round 3: G16's cap on abandoned provider calls). */
    fun runningCount(name: BoundedName): Int = inFlight.keys.count { it == name.key || it.startsWith(name.key + ":") }

    private fun takeSlot(name: String, queueMs: Long): Boolean {
        val deadline = System.nanoTime() + queueMs * 1_000_000L
        while (inFlight.putIfAbsent(name, true) != null) {
            if (System.nanoTime() >= deadline) return false
            try { Thread.sleep(QUEUE_POLL_MS) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false }
        }
        return true
    }

    /**
     * Runs [work] under [name], at most one in flight per name and [slot] (a caller whose calls must not block each other names a slot;
     * the slot only keeps them apart and is never said in a line). A line says the closed name and a class, a cap or nothing else.
     */
    fun <T : Any> run(
        name: BoundedName,
        capMs: Long,
        log: (SafeLine) -> Unit = {},
        onTimeout: () -> Unit = {},
        queueMs: Long = 0L,
        slot: String? = null,
        work: () -> T?,
    ): BoundedResult<T> = runCore(keyOf(name, slot), capMs, { said -> log(typedLine(name, said)) }, onTimeout, queueMs, work)

    /** What a [run] has to say: said once, in the typed or the text form, by whoever called. */
    internal sealed class Said {
        object Busy : Said()
        class Threw(val t: Throwable) : Said()
        class NoThread(val t: Throwable) : Said()
        object Interrupted : Said()
        class Hung(val capMs: Long) : Said()
    }

    private fun typedLine(name: BoundedName, said: Said): SafeLine {
        val who = Arg.line(SafeLine.of(name.word))
        return when (said) {
            Said.Busy -> SafeLine.of(MiscLines.BC_BUSY, who)
            is Said.Threw -> SafeLine.of(MiscLines.BC_THREW, who, Arg.failure(said.t))
            is Said.NoThread -> SafeLine.of(MiscLines.BC_NO_THREAD, who, Arg.failure(said.t))
            Said.Interrupted -> SafeLine.of(MiscLines.BC_INTERRUPTED, who)
            is Said.Hung -> SafeLine.of(MiscLines.BC_HUNG, who, Arg.ms(said.capMs))
        }
    }

    private fun <T : Any> runCore(
        name: String,
        capMs: Long,
        say: (Said) -> Unit,
        onTimeout: () -> Unit,
        queueMs: Long,
        work: () -> T?,
    ): BoundedResult<T> {
        if (!takeSlot(name, queueMs)) {
            val now = System.currentTimeMillis()
            val last = busyLoggedAt[name]
            if (last == null || now - last >= BUSY_QUIET_MS) {
                busyLoggedAt[name] = now
                say(Said.Busy)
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
                runCatching { say(Said.Threw(t)) }
            } finally {
                inFlight.remove(name)
                busyLoggedAt.remove(name) // round 3 (Kotlin L4): per-publish names would otherwise grow the map for ever
            }
        }.apply { isDaemon = true; this.name = name }
        try {
            worker.start()
        } catch (t: Throwable) {
            inFlight.remove(name)
            runCatching { say(Said.NoThread(t)) }
            return BoundedResult.Threw(t)
        }
        try {
            worker.join(capMs)
        } catch (e: InterruptedException) {
            runCatching(onTimeout)
            worker.interrupt()
            Thread.currentThread().interrupt() // not swallowed: the caller's own cancellation still stands
            runCatching { say(Said.Interrupted) }
            return BoundedResult.TimedOut
        }
        if (worker.isAlive) {
            runCatching(onTimeout)
            worker.interrupt()
            runCatching { say(Said.Hung(capMs)) }
            return BoundedResult.TimedOut
        }
        return result.get() ?: BoundedResult.NoValue
    }

    /**
     * Like [run], for work that opens something that must be closed (a shell stream). It is closed exactly once: by the
     * work when it ends, by the caller when it gives up, or, when it only opens after the caller gave up, right then.
     */
    fun <R : AutoCloseable, T : Any> runWithResource(
        name: BoundedName,
        capMs: Long,
        log: (SafeLine) -> Unit = {},
        slot: String? = null,
        open: () -> R,
        use: (R) -> T?,
    ): BoundedResult<T> = withResource(keyOf(name, slot), capMs, { said -> log(typedLine(name, said)) }, open, use)

    private fun <R : AutoCloseable, T : Any> withResource(
        name: String,
        capMs: Long,
        say: (Said) -> Unit,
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
        return runCore(name, capMs, say, onTimeout = { gaveUp.set(true); closeIfHeld() }, queueMs = 0L) {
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
