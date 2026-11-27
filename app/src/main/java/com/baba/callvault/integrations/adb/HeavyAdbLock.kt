/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * The heavy ADB lock (G06-A, BabApps #436, CH08): serialises the ADB work that holds the connection for a while or tears
 * it down and rebuilds it (the daemon launch, loopback arm and disarm, the Shizuku heal, the update install stream).
 *
 * It replaces the old plain monitor `heavyOperationLock`. A monitor can only be waited on forever, and it says nothing
 * about who holds it. This is a [ReentrantLock] (re-entrant like the monitor, so arming inside a launch still works) that
 * names its holder, with two ways in:
 *  - [withLockWaiting]: waits in [SLICE_MS] slices and asks `stop` before each one. A caller whose stop fired returns
 *    `onBusy(holder)` and never runs its block. Only the launcher uses it.
 *  - [withLockBlocking]: waits as the monitor did. Every other site.
 *
 * Never write `synchronized(heavyAdbLock)`: Kotlin compiles it on this wrapper's own monitor, which excludes nothing.
 * HeavyLockMonitorGuardTest fails on it. The lock order is unchanged: this lock first, then AdbShell's connect lock.
 */
class HeavyAdbLock {

    @PublishedApi
    internal val lock = ReentrantLock()

    /** Who holds it now (`<what> on <thread>`), for the log. Written only by the holding thread. */
    @Volatile
    @PublishedApi
    internal var holder: String? = null

    /** Who holds the lock now, or null when it is free. A snapshot, for a log line only. */
    val holderName: String? get() = holder

    val isHeldByCurrentThread: Boolean get() = lock.isHeldByCurrentThread

    /** Runs [block] holding the lock, waiting for it as long as it takes (the old monitor's behaviour). */
    inline fun <T> withLockBlocking(what: String, block: () -> T): T {
        lock.lock()
        val outer = enter(what)
        try {
            return block()
        } finally {
            exit(outer)
        }
    }

    /**
     * Runs [block] holding the lock. Waits in [SLICE_MS] slices, asking [stop] before each, so a waiting caller can give
     * up. When [stop] says so (before the first try, or right after the lock was taken), returns [onBusy] with the
     * holder's name and never runs [block]; a lock taken that way is released at once.
     * An interrupt while waiting does not end the wait (the monitor ignored it too); the flag is set again for [block].
     */
    inline fun <T> withLockWaiting(what: String, noinline stop: () -> Boolean, onBusy: (holder: String?) -> T, block: () -> T): T {
        if (!acquireWaiting(stop)) return onBusy(holder)
        // A stop that fired during the last slice: give the lock back at once, never run the block (G06-A r2). A stop
        // that throws gives it back too, so the lock never leaks (r3).
        val stopped = try {
            stop()
        } catch (t: Throwable) {
            lock.unlock()
            throw t
        }
        if (stopped) {
            val busyHolder = holder
            lock.unlock()
            return onBusy(busyHolder)
        }
        val outer = enter(what)
        try {
            return block()
        } finally {
            exit(outer)
        }
    }

    /** True once this thread holds the lock; false when [stop] said to give up first (the lock is then NOT held). */
    @PublishedApi
    internal fun acquireWaiting(stop: () -> Boolean): Boolean {
        var interrupted = false
        try {
            // Each turn is a timed wait of one slice, and the loop ends when the lock is taken or [stop] says so.
            while (!stop()) {
                try {
                    if (lock.tryLock(SLICE_MS, TimeUnit.MILLISECONDS)) return true
                } catch (_: InterruptedException) {
                    // Cleared by the throw; remembered and set again below, so it is not lost and does not spin.
                    interrupted = true
                }
            }
            return false
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /** Names this thread as the holder. Returns the outer holder's name (a re-entrant entry) to restore on [exit]. */
    @PublishedApi
    internal fun enter(what: String): String? {
        val outer = holder
        holder = "$what on ${Thread.currentThread().name}"
        return outer
    }

    /**
     * Restores the outer holder's name and releases one hold. [ReentrantLock.unlock] itself checks the identity: it
     * throws when this thread does not hold the lock, so no other thread's hold can be released from here.
     */
    @PublishedApi
    internal fun exit(outer: String?) {
        holder = if (lock.holdCount > 1) outer else null
        lock.unlock()
    }

    companion object {
        /** One wait slice; a stop is seen within this. */
        const val SLICE_MS = 250L
    }
}
