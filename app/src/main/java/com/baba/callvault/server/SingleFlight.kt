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
class SingleFlight<T>(private val restrictedWaitMs: Long = RESTRICTED_WAIT_MS) {

    private var current: CompletableFuture<T>? = null

    /** True while [current] is a restricted run (a background probe, see [runRestrictedIfIdle]). */
    private var currentRestricted = false

    /**
     * @param onJoin called on a caller that joined a run already in progress, before it waits.
     * @param joinTimeoutMs how long a joiner waits for the run it joined before it gives up with a [TimeoutException]
     *   (the run itself carries on for its own caller); null waits as long as the run takes. Nothing passes it yet:
     *   RecorderBackend is the call site and keeps the old behaviour until it chooses a deadline (C133).
     * @param block the work; runs on the first caller's own thread.
     */
    fun run(onJoin: () -> Unit = {}, joinTimeoutMs: Long? = null, block: () -> T): T {
        var waitedForRestricted = false
        while (true) {
            val joined: CompletableFuture<T>?
            val mine: CompletableFuture<T>?
            val restricted: Boolean
            synchronized(this) {
                val running = current
                if (running != null) {
                    joined = running
                    mine = null
                    restricted = currentRestricted
                } else {
                    joined = null
                    mine = CompletableFuture<T>().also { current = it; currentRestricted = false }
                    restricted = false
                }
            }
            if (joined != null && restricted) {
                // A background probe's run took restricted routes; a call must not take its result or inherit its limits.
                // Give it a short bounded wait to get out of the way, then bring the recorder up unrestricted ourselves:
                // the ADB locks serialise any overlap, and a call is never held for the probe's whole budget.
                if (waitedForRestricted) return block()
                waitedForRestricted = true
                onJoin()
                runCatching { joined.get(restrictedWaitMs, TimeUnit.MILLISECONDS) }
                continue
            }
            if (joined != null) {
                onJoin()
                return try {
                    if (joinTimeoutMs == null) joined.get() else joined.get(joinTimeoutMs, TimeUnit.MILLISECONDS)
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
            }
            return lead(mine!!, block)
        }
    }

    private fun lead(future: CompletableFuture<T>, block: () -> T): T {
        try {
            val result = block()
            future.complete(result)
            return result
        } catch (t: Throwable) {
            future.completeExceptionally(t)
            throw t
        } finally {
            synchronized(this) { current = null; currentRestricted = false }
        }
    }

    /**
     * A restricted run (a background probe: no switch-on, no prompting routes) that never leads a run others can join:
     * it starts only when nothing is in flight, and returns null (the caller logs the skip) when something is.
     * An unrestricted [run] that arrives meanwhile does not take its result (see [run]).
     */
    fun runRestrictedIfIdle(block: () -> T): T? {
        val mine = synchronized(this) {
            if (current != null) return null
            CompletableFuture<T>().also { current = it; currentRestricted = true }
        }
        return lead(mine, block)
    }

    companion object {
        /** How long a call's bring-up waits for a restricted run before it brings the recorder up itself. */
        const val RESTRICTED_WAIT_MS = 3_000L
    }
}
