/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The app-wide point of contact between the sideload hand-over and the launcher / a call's bring-up (W5 G04-D2 §2.6). Two volatile reads and
 * two volatile writes; nothing here blocks, so the call path gains no wait of its own.
 */
internal object SideloadHandover {
    @Volatile private var runner: SideloadHandoverRunner? = null

    /** True from just before the launcher's kill until `launchOnce` returns: the runner skips with LAUNCHER_LIVE while it is set. */
    @Volatile var launcherLive: Boolean = false
        private set

    fun install(r: SideloadHandoverRunner?) { runner = r }

    /** A hand-over is ASKED or STARTED: the launcher waits for it instead of killing the stale recorder. */
    fun inFlight(): Boolean = runner?.inFlight() == true

    /**
     * The launcher holds a LIVE, round-tripping ADB shell and is about to clear and kill (after SHELL_READY, before `launchOnce`): it is proven
     * able to replace the recorder, so a pending hand-over is withdrawn (a system act, never counted). Returns true when one was withdrawn.
     */
    fun launcherAboutToKill(): Boolean {
        launcherLive = true
        return runner?.withdraw() == true
    }

    fun launcherDone() { launcherLive = false }

    private val arrivedByHandover = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Runs [arm] with the arrival flag set for a recorder that came with a HANDOVER nonce (r2 Kotlin H1). `arm` is `onBinderReceived`, which reads the flag
     * ([isArrivingByHandover]) into the delivery's ready record: set after the arm it was read too early (no `HO_LATE_START` at the real arrival) and then
     * fired at the NEXT unrelated binder. It is cleared again whatever `arm` does, so it can never outlive the arrival.
     */
    fun <T> armingByHandover(isHandover: Boolean, arm: () -> T): T {
        if (!isHandover) return arm()
        arrivedByHandover.set(true)
        try {
            return arm()
        } finally {
            arrivedByHandover.set(false)
        }
    }

    private class Refusal(val nonce: String, val why: SuccessorArrival.RefuseWhy)

    @Volatile private var arrivalRefusal: Refusal? = null

    /** The provider refused a HANDOVER arrival AFTER consuming its nonce: the runner reads why (not a failed try unless the old recorder could not be ended). */
    fun noteArrivalRefused(nonce: String?, why: SuccessorArrival.RefuseWhy) {
        if (nonce != null) arrivalRefusal = Refusal(nonce, why)
    }

    @Volatile private var arrivalEndedNonce: String? = null

    /** The provider finished handling the HANDOVER arrival of [nonce] (accepted, refused or threw): the runner's wait ends at once (r2b R2-M2). */
    fun noteArrivalEnded(nonce: String?) { arrivalEndedNonce = nonce }

    fun arrivalEndedFor(nonce: String): Boolean = arrivalEndedNonce == nonce

    fun arrivalRefusalFor(nonce: String): SuccessorArrival.RefuseWhy? = arrivalRefusal?.takeIf { it.nonce == nonce }?.why

    /**
     * True while a hand-over arrival is being armed. Read once per delivery, where [RecorderConnection] makes its ready record; the work that runs
     * later (a replay) reads the record, never this flag, which is cleared as soon as the arm ends.
     */
    fun isArrivingByHandover(): Boolean = arrivedByHandover.get()

    /** A call's bring-up, with the call ANSWERED and the nonce not yet consumed: the hand-over steps aside. Never while RINGING. */
    fun callAnswered(): Boolean = runner?.withdraw(SideloadHandoverRunner.Outcome.WITHDRAWN_BY_CALL) == true

    /**
     * A call's bring-up (W5 G04-D2 §2.6, R2-H1): when a hand-over is in flight, reads the phase (in-process reads, no I/O of its own) and withdraws
     * it only on ANSWERED, an unreadable phase included. While RINGING or NONE it does nothing: the bring-up joins the launcher's wait instead.
     * With nothing in flight no phase is read at all. [phase] is a seam. Never throws.
     */
    fun onCallBringUp(phase: () -> CallPhase.Phase): Boolean {
        if (!inFlight()) return false
        val p = runCatching(phase).getOrDefault(CallPhase.Phase.ANSWERED)
        return p == CallPhase.Phase.ANSWERED && callAnswered()
    }
}

/**
 * The launcher's wait for an in-flight hand-over (W5 G04-D2 §2.6, review r3 L1): bounded by the hand-over's own budget and stop-aware. Pure over
 * its inputs. The waiters of this: the launcher (holding `heavyAdbLock` for up to [BUDGET_MS]), which post-update recovery, the keep-alive tick
 * and a call's bring-up all enter; a call that joins is ended at once by its STOP. Off Wi-Fi the launcher never reaches its withdraw, so the
 * hand-over wins; on Wi-Fi a hand-over that has not armed in time loses to the launcher, which withdraws it at SHELL_READY.
 */
internal object HandoverWait {
    /** [BUDGET]: the wait ran out while the hand-over was still in flight. */
    enum class Result { CONNECTED, STOPPED, NONE, BUDGET }

    /**
     * The runner's real longest pass (r2 Kotlin M4): 1 s recheck + 1 s level read + 2 s transaction + 10 s arrival + 5 s swap = 19 s. A shorter budget let
     * the launcher stop waiting and kill during a consumed, mid-swap hand-over (two hosts raced). The wait still ends at once when the hand-over ends.
     */
    const val BUDGET_MS = SideloadHandoverRunner.MAX_IN_FLIGHT_MS
    const val POLL_MS = 100L

    fun await(
        inFlight: () -> Boolean, isConnected: () -> Boolean, stopped: () -> Boolean,
        now: () -> Long, sleep: (Long) -> Unit, budgetMs: Long = BUDGET_MS,
    ): Result {
        val start = now()
        // The loop ends at the budget, at the connection, at the call's STOP, or when no hand-over is in flight any more.
        while (now() - start < budgetMs) {
            if (isConnected()) return Result.CONNECTED
            if (stopped()) return Result.STOPPED
            if (!inFlight()) return Result.NONE
            sleep(POLL_MS)
        }
        return if (isConnected()) Result.CONNECTED else Result.BUDGET
    }
}
