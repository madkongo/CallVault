/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * What the drain thread waits on while a takeover runs (G02-D2, design §3.2 step 5, r5 L5, M8): a lock, a condition and a state word. It
 * never polls. A flag is set under the lock BEFORE the signal, and the waiter reads the word before it waits, so a stop that was
 * signalled before the waiter began waiting is never lost. The word only grows (a flag stays set).
 */
class TakeoverSignal {
    companion object {
        const val STOP = 1
        const val FIRST = 2
        const val GATE_PASS = 4
        const val GATE_FAIL = 8
        const val RELAY_END = 16
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var word = 0

    /** Sets [flag] and wakes the waiter. Safe from any thread. */
    fun set(flag: Int) {
        lock.lock()
        try { word = word or flag; changed.signalAll() } finally { lock.unlock() }
    }

    /** The current word. */
    fun current(): Int {
        lock.lock()
        try { return word } finally { lock.unlock() }
    }

    /** True when [flag] is set now. */
    fun has(flag: Int): Boolean = current() and flag != 0

    /**
     * Waits until any flag of [mask] is set or [timeoutMs] passes; returns the word's bits within [mask] (0 on a timeout). Checks the
     * word first, so a flag set before this call returns at once. The wait is an absolute deadline, not a sum of short sleeps.
     */
    fun await(mask: Int, timeoutMs: Long): Int {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
        lock.lock()
        try {
            while (word and mask == 0) {
                if (left <= 0L) return 0
                left = changed.awaitNanos(left)
            }
            return word and mask
        } finally { lock.unlock() }
    }
}
