/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.utils.AppLogger
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

/**
 * One heavy model in memory at a time (#378, M2, M3).
 *
 * Whisper and the summariser are ~2.5 GB and 12 threads together, slower and hotter than one after the other, and the
 * pairing has crashed (C83). One process-wide permit, held:
 * - by the transcription runner around the WHOLE on-device part of one recording (first decode plus every fallback);
 * - by `SummaryEngine.withModel` around load, generate(s) and free;
 * - by a clip around its single decode.
 * Cloud runs never take it.
 *
 * Fair: kotlinx `Mutex` grants the lock first come, first served (its KDoc: "The mutex is fair"), so a tap waits only
 * behind the recording being decoded now.
 *
 * Lock order is permit, then `NativeBackendGate`, everywhere (a source scan holds it). The holder is the real token
 * (real name included) and is compared by identity, never by `CallEndLog.safeName` (M2).
 */
object HeavyModelPermit {

    private const val TAG = "CV:HeavyModelPermit"

    private val mutex = Mutex()
    private val holderFlow = MutableStateFlow<RunToken?>(null)
    private val releaseHooks = CopyOnWriteArrayList<() -> Unit>()

    /** The run holding the permit, from the moment it acquires it (so a model load is covered) until it releases. */
    val holder: StateFlow<RunToken?> = holderFlow.asStateFlow()

    val isHeld: Boolean get() = holderFlow.value != null

    fun isHeldBy(token: RunToken): Boolean = holderFlow.value === token

    /** Fails fast when [token] does not hold the permit: an engine entered outside it is a bug (M3). */
    fun assertHeldBy(token: RunToken) {
        check(isHeldBy(token)) { "the heavy-model permit is not held by this run (${token.kind})" }
    }

    /**
     * Runs [block] holding the permit for [token]. Waits FIFO; the wait is cancellable, and a cancel while waiting
     * releases nothing (the lock was never taken). The permit is released exactly once on success, throw, cancel or
     * interrupt, and every release hook runs after it.
     */
    suspend fun <T> withPermit(token: RunToken, block: suspend () -> T): T {
        // Owner = token: a run that tries to take the permit twice fails at once instead of waiting on itself.
        mutex.lock(token)
        try {
            holderFlow.value = token
            return block()
        } finally {
            holderFlow.value = null
            mutex.unlock(token)
            fireReleaseHooks()
        }
    }

    /**
     * Takes the permit now, or answers false at once when anyone holds it: the check and the take are one atomic step
     * (`Mutex.tryLock`), so a clip cannot slip in between a Busy check and a lock (r2). Pair with [release].
     */
    fun tryAcquire(token: RunToken): Boolean {
        if (!mutex.tryLock(token)) return false
        holderFlow.value = token
        return true
    }

    /** Releases a permit taken by [tryAcquire], exactly once, and runs the release hooks. */
    fun release(token: RunToken) {
        check(holderFlow.value === token) { "release by a run that does not hold the permit" }
        holderFlow.value = null
        mutex.unlock(token)
        fireReleaseHooks()
    }

    /**
     * Called after every release, off the release path's lock. G10-B wires the kick (§3.9) here; A only exposes it.
     * A hook must not block: it runs on the releasing run's thread.
     */
    fun addReleaseHook(hook: () -> Unit) { releaseHooks += hook }

    fun removeReleaseHook(hook: () -> Unit) { releaseHooks -= hook }

    private fun fireReleaseHooks() {
        releaseHooks.forEach { hook ->
            runCatching(hook).onFailure { AppLogger.w(TAG, "A release hook failed: ${it.javaClass.simpleName}") }
        }
    }
}
