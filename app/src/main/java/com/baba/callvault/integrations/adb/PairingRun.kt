/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines

/**
 * One pairing handshake under a deadline (N2-035). The handshake runs on a daemon worker; when it does not answer within
 * [budgetMs] the caller is released with [Result.TimedOut] and the worker is interrupted. The library's pairing socket has no connect
 * or read timeout and is private, and an interrupt does not wake a blocking socket read, so a hung worker can NOT be ended from here:
 * it is abandoned and leaks its thread and socket until the process dies. What a late answer would have said is never used. The
 * handshake runs on a manager of its own ([AdbConnectionManager.forPairing]), so an abandoned worker holds no lock that a connect
 * waits for.
 *
 * An abandoned worker must not make pairing unavailable for the rest of the process: every run takes a slot of its own, so a later
 * "Try again" starts a fresh handshake while an abandoned one still hangs. The leak is bounded by [MAX_ABANDONED] live handshakes
 * (counted atomically, in flight or abandoned); past it a run is [Result.Busy], which ends as [PairingOutcome.STUCK]: the notice tells
 * the user to restart the phone (the keep-alive keeps the process running, so closing the app does not end it), because only the process ending frees those sockets.
 */
object PairingRun {

    /** How the handshake ended. [Threw] carries the exception class only; its message is never used. */
    sealed class Result {
        object Paired : Result()
        /** `pair()` returned false: the code was not accepted. */
        object Rejected : Result()
        data class Threw(val error: Throwable) : Result()
        object TimedOut : Result()
        /** An earlier handshake that never answered is still running: this one was not started. */
        object Busy : Result()
    }

    /** Longest the user waits for one handshake. */
    const val PAIR_BUDGET_MS = 20_000L

    /** Most handshakes that may be hung and abandoned at once; the next run is [Result.Busy]. Bounds the leaked threads and sockets. */
    const val MAX_ABANDONED = 3

    private val runCounter = java.util.concurrent.atomic.AtomicLong()

    /** Handshake workers that were started and have not ended, in flight or abandoned. Taken before the start, so the cap is exact. */
    private val live = java.util.concurrent.atomic.AtomicInteger()

    private fun tryTakeLive(): Boolean {
        if (live.incrementAndGet() <= MAX_ABANDONED) return true
        live.decrementAndGet() // over the cap: this run is not started, so it does not count
        return false
    }

    /** Handshake workers still alive (in flight or abandoned). */
    internal fun liveCount(): Int = live.get()

    /** Runs [pair] through [BoundedCall] (a daemon worker in a slot of its own, interrupted when the budget passes). */
    fun run(budgetMs: Long, log: (SafeLine) -> Unit = {}, pair: () -> Boolean): Result {
        if (!tryTakeLive()) return Result.Busy  // the service says it (PAIR_BUSY)
        val slot = "run${runCounter.incrementAndGet()}"
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        fun release() { if (released.compareAndSet(false, true)) live.decrementAndGet() }
        val bounded = BoundedCall.run(BoundedName.PAIR_HANDSHAKE, budgetMs, log = log, slot = slot) { try { pair() } finally { release() } }
        if (bounded is BoundedResult.Busy || bounded is BoundedResult.NoValue) release() // the worker never ran, or ended without our lambda
        return when (val r = bounded) {
            is BoundedResult.Done -> if (r.value) Result.Paired else Result.Rejected
            is BoundedResult.Threw -> Result.Threw(r.error)
            BoundedResult.TimedOut -> Result.TimedOut
            BoundedResult.Busy -> Result.Busy
            BoundedResult.NoValue -> Result.TimedOut
        }
    }
}

/**
 * Every way the pairing service can end without a working pairing, as the notice the user gets with [Try again] (N2-070). A closed
 * set, so each ends in a localized text and a typed log word, never a raw exception.
 */
enum class PairingOutcome {
    NO_WIFI,
    WD_NEVER_ON,
    NO_DIALOG,
    WRONG_CODE,
    DID_NOT_FINISH,

    /** Earlier handshakes are still hung: only closing and reopening the app frees them (N2-035). */
    STUCK;

    companion object {
        /** The outcome of a handshake that did not pair. [Result.Paired] has none. */
        fun of(result: PairingRun.Result): PairingOutcome? = when (result) {
            PairingRun.Result.Paired -> null
            PairingRun.Result.Rejected -> WRONG_CODE
            is PairingRun.Result.Threw -> DID_NOT_FINISH
            PairingRun.Result.TimedOut -> DID_NOT_FINISH
            PairingRun.Result.Busy -> STUCK
        }
    }

    /** The outcome as a closed word for a log line, wrapped by the caller as `Arg.line(outcome.line())`. */
    fun line(): SafeLine = SafeLine.of(
        when (this) {
            NO_WIFI -> AdbLines.PO_NO_WIFI
            WD_NEVER_ON -> AdbLines.PO_WD_NEVER_ON
            NO_DIALOG -> AdbLines.PO_NO_DIALOG
            WRONG_CODE -> AdbLines.PO_WRONG_CODE
            DID_NOT_FINISH -> AdbLines.PO_DID_NOT_FINISH
            STUCK -> AdbLines.PO_STUCK
        },
    )
}
