/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Runs one piece of work at a time for ALL callers: while a run is in progress, any other caller does not start its
 * own, it waits for that run and takes its result.
 *
 * Why: bringing the recorder up (launch, then clearing leftovers) must happen once per cold start, however many paths
 * ask for it at the same moment (the call, the keep-alive, the VoIP arm, app start). The launch itself was already
 * serialised on the ADB lock, but each waiting caller then ran its own "clear other recorder processes" step against
 * the host the first one had just started (BabApps #95: "Clearing 1 other recorder process(es)" twice, 44 ms apart,
 * 0.27 s before the capture was invalidated). A caller that arrives after the run has finished starts a new run, which
 * is a cheap no-op when the recorder is already up.
 */
class SingleFlight<T> {

    companion object {
        /** One wait of a stop-aware joiner (W3-G06 §2.5). */
        const val JOIN_SLICE_MS = 250L
    }

    /** The run in flight, or null. Written only under this object's monitor; cleared only by the run that set it. */
    @Volatile
    private var current: CompletableFuture<T>? = null

    /**
     * True while a run is in progress (G06-A, #280). A plain volatile read, no lock. It can be stale by the time it is
     * used, so it is never a promise that a later [run] will or will not join.
     */
    val isRunning: Boolean get() = current != null

    /**
     * @param onJoin called on a caller that joined a run already in progress, before it waits.
     * @param joinTimeoutMs how long a joiner waits for the run it joined before it gives up with a [TimeoutException]
     *   (the run itself carries on for its own caller); null waits as long as the run takes. Nothing passes it yet:
     *   RecorderBackend is the call site and keeps the old behaviour until it chooses a deadline (C133).
     * @param block the work; runs on the first caller's own thread.
     */
    /**
     * @param joinStop a JOINER's stop (W3-G06 §2.5): it waits in [JOIN_SLICE_MS] slices and asks this before each, so a call whose
     *   STOP arrived leaves the run it joined at once. The run itself carries on for its own caller.
     * @param onJoinStopped what a joiner whose [joinStop] fired returns instead of the run's result.
     */
    fun run(
        onJoin: () -> Unit = {},
        joinTimeoutMs: Long? = null,
        joinStop: () -> Boolean = { false },
        onJoinStopped: (() -> T)? = null,
        block: () -> T,
    ): T {
        val joined: CompletableFuture<T>?
        val mine: CompletableFuture<T>?
        synchronized(this) {
            val running = current
            if (running != null) {
                joined = running
                mine = null
            } else {
                joined = null
                mine = CompletableFuture<T>().also { current = it }
            }
        }
        if (joined != null) {
            onJoin()
            return try {
                when {
                    onJoinStopped != null -> joinInSlices(joined, joinStop, onJoinStopped)
                    joinTimeoutMs == null -> joined.get()
                    else -> joined.get(joinTimeoutMs, TimeUnit.MILLISECONDS)
                }
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        }
        val future = mine!!
        // The slot is freed BEFORE the result is published. Freed after (as it was), a joiner woken by the result that
        // asked again at once could still find this finished run in the slot and take its stale result instead of
        // starting a run of its own (measured: SingleFlightTest).
        val result = try {
            block()
        } catch (t: Throwable) {
            release(future)
            future.completeExceptionally(t)
            throw t
        }
        release(future)
        future.complete(result)
        return result
    }

    /** A stop-aware join: the run's result, or [onStopped]'s once [stop] fires between two slices. */
    private fun joinInSlices(joined: CompletableFuture<T>, stop: () -> Boolean, onStopped: () -> T): T {
        while (true) {
            if (stop()) return onStopped()
            try {
                return joined.get(JOIN_SLICE_MS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // the run is still going: ask the stop again
            }
        }
    }

    /** Frees the slot only if it still holds [mine] (#280): a run can never clear a newer run's slot. */
    private fun release(mine: CompletableFuture<T>) {
        synchronized(this) { if (current === mine) current = null }
    }
}
