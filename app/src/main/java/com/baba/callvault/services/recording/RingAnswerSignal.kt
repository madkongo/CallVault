/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The ring listener's "this call was answered", as something the hold loop can WAIT on (G03 design §5.2, N2-060): the loop used
 * to sleep a whole poll interval and look afterwards, so an answer seen by the listener waited for the next turn. One signal per
 * call: [reset] at the call's start, [complete] when the listener proves the answer.
 *
 * The listener's memory ([VoipRingMemory]) can also say "answered" without calling [complete] (it is filled by another thread),
 * so [await] looks at [alsoAnswered] between short slices: a release is never more than one slice late.
 */
internal class RingAnswerSignal {

    private val current = AtomicReference(CompletableDeferred<Unit>())

    /** A new call: forget any earlier answer. */
    fun reset() { current.set(CompletableDeferred()) }

    /** The listener saw this call answered: wakes a waiting loop at once. */
    fun complete() { current.get().complete(Unit) }

    /** True when the answer is already in. */
    fun isCompleted(): Boolean = current.get().isCompleted

    /**
     * Waits up to [ms] for the answer. True the moment [complete] was called or [alsoAnswered] says so; false when [ms] passed
     * without one. A call that ends releases its waiter through the hold's own job cancellation, never through this class.
     */
    suspend fun await(ms: Long, alsoAnswered: () -> Boolean, sliceMs: Long = SLICE_MS): Boolean {
        val signal = current.get()
        var left = ms
        val slices = (ms / sliceMs).toInt() + 1
        for (turn in 0 until slices) {
            if (signal.isCompleted || alsoAnswered()) return true
            if (left <= 0L) return false
            val step = minOf(sliceMs, left)
            if (withTimeoutOrNull(step) { signal.await(); true } == true) return true
            left -= step
        }
        return signal.isCompleted || alsoAnswered()
    }

    companion object {
        const val SLICE_MS = 100L
    }
}
