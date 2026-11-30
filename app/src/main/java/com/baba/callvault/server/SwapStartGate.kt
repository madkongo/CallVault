/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * The successor swap and a capture start never overlap (W3-G06 appendix B; W3-G13 §3.6).
 *
 * - **Swap side** ([SuccessorArrival.handle]): [tryBeginSwap] takes the write lock ONCE and never waits. Not taken (a start is in progress) means the
 *   successor is refused as busy and exits; the mic heal retries later. No writer is ever queued, so a start never waits behind a queued writer. Inside
 *   the lock the work is capped ([bounded]): the busy read 500 ms, the kill of the others 2 s.
 * - **Start side** ([start]): takes the read lock for at most [START_WAIT_MS] around "read the held recorder, make the start call", and uses the recorder
 *   it holds AFTER acquiring (the held recorder replaces the passed one whenever it is a different recorder that answers a ping). On the now pathological timeout it waits up to
 *   [SWAP_GRACE_MS] more while a swap is in progress, re-reads, and proceeds: a start is never refused because of the gate.
 * - Rule: an `arm` hook never waits on another thread's start. The swap thread holds the write lock when it arms, and the write lock holder may also
 *   take the read lock (a downgrade is allowed), so a hook that starts a capture on the swap thread cannot deadlock.
 * - If the late kill ends the old recorder after the successor was refused, both are gone; the old binder's death runs the normal relaunch (`swapping`
 *   is false by then), and a swap only happens with no call signal.
 */
internal object SwapStartGate {
    const val START_WAIT_MS = 3_000L
    const val SWAP_GRACE_MS = 1_000L
    const val BUSY_READ_CAP_MS = 500L
    const val KILL_CAP_MS = 2_000L

    private val lock = ReentrantReadWriteLock(false)

    private val worker: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "cv-swap-bound").apply { isDaemon = true } }
    }

    /** True when the swap may run now. Never waits. A true must be followed by [endSwap]. */
    fun tryBeginSwap(): Boolean = lock.writeLock().tryLock()

    fun endSwap() {
        if (lock.isWriteLockedByCurrentThread) lock.writeLock().unlock()
    }

    /** [block]'s result, or null when it did not finish in [ms] (it keeps running; the caller treats that as "unknown", never "done"). */
    fun <T : Any> bounded(ms: Long, block: () -> T): T? = try {
        worker.submit<T> { block() }.get(ms, TimeUnit.MILLISECONDS)
    } catch (_: Exception) {
        null
    }

    /**
     * Runs [block] with the recorder to start on: [service] unless its binder died and another is held. [swapping] is read again when the lock wait runs out.
     * Never throws for the gate itself and never refuses: a wait that ran out proceeds on the held recorder.
     */
    fun <T> start(
        service: IRecorderService,
        held: () -> IRecorderService?,
        swapping: () -> Boolean = { SuccessorArrival.swapping },
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        block: (IRecorderService) -> T,
    ): T {
        val read = lock.readLock()
        val got = runCatching { read.tryLock(START_WAIT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        try {
            if (!got) {
                var waited = 0L
                while (swapping() && waited < SWAP_GRACE_MS) { sleep(POLL_MS); waited += POLL_MS }
            }
            return block(current(service, held))
        } finally {
            if (got) read.unlock()
        }
    }

    internal fun current(passed: IRecorderService, held: () -> IRecorderService?): IRecorderService {
        val now = held() ?: return passed
        if (now.asBinder() === passed.asBinder()) return passed
        // The held recorder REPLACES the passed one whenever it is another recorder that answers (design 3.6): after an accepted swap the old
        // recorder is only signalled, so for a few ms it can still be alive. The passed one is kept only when the held one does not answer.
        return if (runCatching { now.asBinder().pingBinder() }.getOrDefault(false)) now else passed
    }

    private const val POLL_MS = 50L
}
