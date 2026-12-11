package com.baba.callvault.services.recording

import java.util.concurrent.atomic.AtomicLong

/**
 * When a Wireless debugging change notification ARRIVED, as opposed to when the watch thread got round to handling it (R4-5).
 * The 3 s windows (revert after our on, reaction to our adbd restart) must be measured from the off itself: a handler that was
 * queued behind a 2 s shell read would otherwise let a real revert fall out of its window.
 *
 * The first arrival of a burst wins (coalesced changes are one handling); [take] consumes it.
 */
internal class WdChangeArrival {
    private val atElapsedMs = AtomicLong(NONE)

    /** Called from the observer: remembers the earliest arrival not yet handled. */
    fun note(nowElapsedMs: Long) {
        atElapsedMs.compareAndSet(NONE, nowElapsedMs)
    }

    /** Called by the handler: the arrival it is handling, or [nowElapsedMs] when none was noted (a direct call). Clears it. */
    fun take(nowElapsedMs: Long): Long {
        val noted = atElapsedMs.getAndSet(NONE)
        return if (noted == NONE) nowElapsedMs else minOf(noted, nowElapsedMs)
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
    }
}
