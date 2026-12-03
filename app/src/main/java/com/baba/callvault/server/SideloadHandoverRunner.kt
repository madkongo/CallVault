/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.SideloadHandoverPolicy.Decision
import com.baba.callvault.server.SideloadHandoverPolicy.Tries

/**
 * The sideload hand-over's runner (W5 G04-D2 §2.4, §2.5, §2.6). It runs one pass at a time on the process scope, holds NO lock
 * while it asks or waits, and every external fact comes through [Deps], so the whole sequence is tested with fakes. Nothing here blocks a
 * call: the only waiter on it is the launcher's bounded, stop-aware `awaitHandover` (through [inFlight]).
 */
internal class SideloadHandoverRunner(private val deps: Deps) {

    /** What the stale daemon answered. [NoAnswer] (bounded 1 s) is a failure, [Unsupported] (null) is an older daemon: neither is "refused". */
    sealed interface Answer {
        data object NoAnswer : Answer
        data object Unsupported : Answer
        data class Refused(val code: HandoverRefusal.Code?) : Answer
        data object Started : Answer
    }

    /** How the run ended, for the always-on `HO_*` line. */
    enum class Outcome { SKIPPED, ARRIVED, UNSUPPORTED, REFUSED, NO_ANSWER, TIMED_OUT, WITHDRAWN_BY_LAUNCHER, WITHDRAWN_BY_CALL, CONSUMED_THEN_ARRIVED, CONSUMED_NOT_ARRIVED }

    interface Deps {
        fun snapshot(): Snapshot
        /** The persisted counters for this stale daemon, already reset when the pid, start ticks or boot changed. */
        fun loadTries(stalePid: Int, staleStartTicks: Long): Tries
        fun saveTries(t: Tries)
        /** The call phase, read NOW. */
        fun phase(): CallPhase.Phase
        /** The stale daemon's busy dump: true busy, false free, null no answer (500 ms bounded). */
        fun staleBusy(): Boolean?
        fun newNonce(): String
        fun ask(installedApk: String, nonce: String): Answer
        /** True once a recorder from the installed APK is held and alive. */
        fun successorArrived(): Boolean
        /** Polls [isDone] for at most [timeoutMs]; true when it became true. Stop-aware: ends at once when [cancelled]. */
        fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean): Boolean
        fun nowElapsed(): Long
        /** The stale daemon's `handover_child` dump (bounded), or null when it did not answer. Read only for a daemon this app asked. */
        fun staleChild(): String? = null
        fun writeMark(stage: Stage)
        fun log(event: Event)
    }

    /** The facts the policy reads that do not need a binder. */
    data class Snapshot(
        val standaloneMode: Boolean, val recordingStopped: Boolean, val recorderHeld: Boolean, val handleAlive: Boolean,
        val installedApk: String?, val handleApk: String?, val launcherLive: Boolean,
        val stalePid: Int, val staleStartTicks: Long,
    )

    enum class Stage { NONE, ASKED, STARTED }

    /** The closed events (typed in the log layer; no paths, no nonce text). */
    sealed interface Event {
        data class Skip(val code: Decision) : Event
        data object Asked : Event
        data class Answered(val answer: Answer) : Event
        data class Done(val outcome: Outcome) : Event
        data object GaveUp : Event
        data object PhaseUnreadable : Event
        /** The stale daemon's hand-over child, read at the next trigger after an ask (§2.7). */
        data class Child(val state: HandoverFacts.ChildState) : Event
        /** A successor stayed as the one host after its app died (§2.10). */
        data object Stayed : Event
        /** The app died with the mark ASKED or STARTED and holds no handle any more (§2.2). */
        data class HandleLost(val at: HandoverFacts.LeftAt) : Event
        /** A recorder armed by hand-over while a call was up; [ms] null = the answer time is unknown (§2.9). */
        data class LateStart(val ms: Long?) : Event
    }

    private val handshake = RespawnHandshake.shared
    @Volatile private var current: RespawnHandshake.Token? = null
    @Volatile private var withdrawn = false
    /** Who withdrew (the launcher or a call's bring-up), for the closed outcome word. */
    @Volatile private var withdrawnBy = Outcome.WITHDRAWN_BY_LAUNCHER
    @Volatile private var inFlightFlag = false
    @Volatile private var unsupportedPid = -1
    private var lastSkip: Decision? = null
    /** The stale daemon this runner last asked, and the last child state told for it (the child is read only for a daemon we asked). */
    private var askedPid = -1
    private var lastChild: HandoverFacts.ChildState? = null

    /** True while a hand-over is ASKED or STARTED: the launcher waits (bounded, stop-aware) instead of cancelling it. */
    fun inFlight(): Boolean = inFlightFlag

    /**
     * Withdraws a hand-over that has not been consumed yet (two volatile writes): the launcher calls it once it HOLDS a live ADB shell, right
     * before its kill; a call's bring-up calls it when the call is ANSWERED. A system act: never counted as a failure. True when a pending
     * nonce was cancelled.
     */
    fun withdraw(by: Outcome = Outcome.WITHDRAWN_BY_LAUNCHER): Boolean {
        withdrawnBy = by
        withdrawn = true
        return handshake.cancel(RespawnHandshake.Kind.HANDOVER)
    }

    /** One pass. Returns [Outcome.SKIPPED] when the policy said no. */
    fun runOnce(): Outcome {
        val snap = deps.snapshot()
        noteChild(snap)
        val tries = deps.loadTries(snap.stalePid, snap.staleStartTicks)
        val decision = decide(snap, tries)
        if (decision != Decision.RUN) { noteSkip(decision); return Outcome.SKIPPED }
        if (unsupportedPid == snap.stalePid) { noteSkip(Decision.NOT_NEEDED); return Outcome.SKIPPED }
        lastSkip = null
        // Re-run the whole policy right before the ask (a call can ring or answer at any moment).
        if (decide(deps.snapshot(), tries) != Decision.RUN) { noteSkip(Decision.ANSWERED); return Outcome.SKIPPED }

        val nonce = deps.newNonce()
        withdrawn = false
        inFlightFlag = true
        try {
            val token = handshake.expect(nonce, RespawnHandshake.Kind.HANDOVER)
            current = token
            deps.writeMark(Stage.ASKED)
            deps.log(Event.Asked)
            askedPid = snap.stalePid
            val answer = deps.ask(snap.installedApk!!, nonce)
            deps.log(Event.Answered(answer))
            return when (answer) {
                Answer.NoAnswer -> { handshake.cancel(token); counted(tries, Outcome.NO_ANSWER) }
                Answer.Unsupported -> { handshake.cancel(token); unsupportedPid = snap.stalePid; finish(Outcome.UNSUPPORTED) }
                is Answer.Refused -> {
                    handshake.cancel(token)
                    // A busy daemon is a system act (it finishes its call), never counted.
                    if (answer.code == HandoverRefusal.Code.BUSY) finish(Outcome.REFUSED) else counted(tries, Outcome.REFUSED)
                }
                Answer.Started -> waitForSuccessor(token, tries)
            }
        } finally {
            current = null
            inFlightFlag = false
            deps.writeMark(Stage.NONE)
        }
    }

    private fun waitForSuccessor(token: RespawnHandshake.Token, tries: Tries): Outcome {
        deps.writeMark(Stage.STARTED)
        val arrived = deps.waitUntil(ARRIVE_WAIT_MS, { withdrawn }) { deps.successorArrived() }
        if (arrived) return finish(Outcome.ARRIVED)
        if (withdrawn) return finish(withdrawnBy)
        // Not arrived: withdraw OUR ask only. If it was already consumed, the provider is mid-swap: wait for it (bounded), never kill.
        if (handshake.cancel(token)) return counted(tries, Outcome.TIMED_OUT)
        val swapped = deps.waitUntil(SWAP_WAIT_MS, { false }) { deps.successorArrived() }
        return if (swapped) finish(Outcome.CONSUMED_THEN_ARRIVED) else counted(tries, Outcome.CONSUMED_NOT_ARRIVED)
    }

    /** `HO_CHILD` at the next trigger after an ask: one bounded read of the stale daemon, told once per change; an unreadable read is told as such. */
    private fun noteChild(snap: Snapshot) {
        if (askedPid <= 0 || askedPid != snap.stalePid || !snap.handleAlive) return
        val state = HandoverFacts.childOf(deps.staleChild())
        if (state == lastChild) return
        lastChild = state
        deps.log(Event.Child(state))
    }

    private fun decide(snap: Snapshot, tries: Tries): Decision {
        val phase = deps.phase()
        return SideloadHandoverPolicy.decide(
            SideloadHandoverPolicy.Inputs(
                snap.standaloneMode, snap.recordingStopped, snap.recorderHeld, snap.handleAlive, snap.installedApk, snap.handleApk,
                phase, inFlightFlag, snap.launcherLive, tries, deps.nowElapsed(),
            ),
        ) { deps.staleBusy() }
    }

    private fun counted(tries: Tries, outcome: Outcome): Outcome {
        val after = tries.failed(deps.nowElapsed())
        deps.saveTries(after)
        if (after.count >= SideloadHandoverPolicy.MAX_COUNTED_TRIES) deps.log(Event.GaveUp)
        return finish(outcome)
    }

    private fun finish(outcome: Outcome): Outcome {
        deps.log(Event.Done(outcome))
        return outcome
    }

    /** `HO_SKIP(code)` only when the code changes. */
    private fun noteSkip(code: Decision) {
        if (code == lastSkip) return
        lastSkip = code
        deps.log(Event.Skip(code))
    }

    companion object {
        /** The ask's own bound is [ASK_BOUND_MS] (in the wiring); the wait for the successor's arrival. */
        const val ARRIVE_WAIT_MS = 10_000L
        const val SWAP_WAIT_MS = 5_000L
        const val ASK_BOUND_MS = 1_000L
    }
}
