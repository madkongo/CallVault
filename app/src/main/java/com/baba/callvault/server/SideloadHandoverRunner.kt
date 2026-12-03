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
        /** The ask timed out after the daemon may have started the child: arrival is awaited, never counted at once. */
        data object StartUnconfirmed : Answer
    }

    /** How the run ended, for the always-on `HO_*` line. */
    enum class Outcome { SKIPPED, ARRIVED, UNSUPPORTED, REFUSED, NO_ANSWER, TIMED_OUT, WITHDRAWN_BY_LAUNCHER, WITHDRAWN_BY_CALL, CONSUMED_THEN_ARRIVED, CONSUMED_NOT_ARRIVED, REFUSED_AT_ARRIVAL }

    interface Deps {
        fun snapshot(): Snapshot
        /** The persisted counters for this stale daemon, already reset when the pid, start ticks or boot changed. */
        fun loadTries(stalePid: Int, staleStartTicks: Long): Tries
        fun saveTries(t: Tries)
        /** The call phase, read NOW. */
        fun phase(): CallPhase.Phase
        /** The reading behind the last [phase] call, for the skip line. */
        fun lastPhaseReading(): CallPhase.Reading? = null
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
        /** Why the provider refused THIS nonce at arrival, once it consumed it (null when it did not refuse). */
        fun arrivalRefusal(nonce: String): SuccessorArrival.RefuseWhy? = null
        /** The provider finished its arrival handling of THIS nonce (accepted, refused or threw). */
        fun arrivalEnded(nonce: String): Boolean = false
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
        /** [reading]: the call phase the decision rested on (null when no phase read was made, or a test fake gave none). */
        data class Skip(val code: Decision, val reading: CallPhase.Reading? = null) : Event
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
    /** One-way latch for the run: set by [withdraw], never reset until the NEXT run's nonce is about to be made (r2 M5). */
    @Volatile private var withdrawn = false
    /** The withdraw really cancelled a pending nonce (false: it came too late, the arrival had consumed it). Set BEFORE [withdrawn]. */
    @Volatile private var withdrawEffective = false
    /** Who withdrew (the launcher or a call's bring-up), for the closed outcome word. */
    @Volatile private var withdrawnBy = Outcome.WITHDRAWN_BY_LAUNCHER
    @Volatile private var inFlightFlag = false
    @Volatile private var unsupportedPid = -1
    private var lastSkip: Decision? = null
    /** The stale daemon this runner last asked, and the last child state told for it (the child is read only for a daemon we asked). */
    private var askedPid = -1
    private var lastChild: HandoverFacts.ChildState? = null

    /**
     * True while a hand-over is ASKED or STARTED: the launcher waits (bounded, stop-aware) instead of cancelling it. It turns false AT ONCE after a withdraw
     * that really cancelled the nonce (r2b R2-M2): the runner may still be inside a bounded step, but nothing is left to wait for.
     */
    fun inFlight(): Boolean = inFlightFlag && !(withdrawn && withdrawEffective)

    /**
     * Withdraws a hand-over that has not been consumed yet: the launcher calls it once it HOLDS a live ADB shell, right before its kill; a call's
     * bring-up calls it when the call is ANSWERED. A system act: never counted as a failure. The pending nonce is invalidated FIRST, then the
     * run's latch is set, so a run that has not yet made its nonce sees the latch and a run that has made it finds it gone. True when a pending
     * nonce was cancelled.
     */
    fun withdraw(by: Outcome = Outcome.WITHDRAWN_BY_LAUNCHER): Boolean {
        withdrawnBy = by
        val cancelled = handshake.cancel(RespawnHandshake.Kind.HANDOVER)
        if (cancelled) withdrawEffective = true
        withdrawn = true
        return cancelled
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

        // From here a withdraw can never be lost (r2 M5): the latch is reset once, before the nonce exists, the nonce and the in-flight flag come
        // BEFORE the second policy read (so a withdraw during that read finds the nonce and cancels it), and nothing resets the latch again.
        withdrawn = false
        withdrawEffective = false
        val nonce = deps.newNonce()
        val token = handshake.expect(nonce, RespawnHandshake.Kind.HANDOVER)
        current = token
        inFlightFlag = true
        var markWritten = false
        try {
            if (withdrawn) { handshake.cancel(token); return finish(withdrawnBy) }
            // Re-run the whole policy right before the ask (a call can ring or answer at any moment); our own in-flight flag is not a reason to skip.
            val again = decide(deps.snapshot(), tries, inFlight = false)
            if (withdrawn) { handshake.cancel(token); return finish(withdrawnBy) }
            if (again != Decision.RUN) { handshake.cancel(token); noteSkip(again); return Outcome.SKIPPED }

            markWritten = true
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
                // The child may be running: its arrival is awaited like a started one (a slow start is not a counted failure by itself).
                Answer.Started, Answer.StartUnconfirmed -> {
                    // A child may run now: this spawn is counted whatever its outcome and saved before the wait (cap and 60 s gap, r2b R2-M1).
                    val spawned = tries.spawned(deps.nowElapsed())
                    deps.saveTries(spawned)
                    if (spawned.spawns >= SideloadHandoverPolicy.MAX_SPAWNS) deps.log(Event.GaveUp)
                    waitForSuccessor(token, nonce, spawned)
                }
            }
        } finally {
            current = null
            inFlightFlag = false
            if (markWritten) deps.writeMark(Stage.NONE)
        }
    }

    private fun waitForSuccessor(token: RespawnHandshake.Token, nonce: String, tries: Tries): Outcome {
        deps.writeMark(Stage.STARTED)
        val arrived = deps.waitUntil(ARRIVE_WAIT_MS, { withdrawn || deps.arrivalRefusal(nonce) != null || deps.arrivalEnded(nonce) }) { deps.successorArrived() }
        if (arrived) return finish(Outcome.ARRIVED)
        // A withdraw that really cancelled the nonce ends the run; one that came after the arrival consumed it did nothing (L3): the swap is waited for.
        if (withdrawn && withdrawEffective) return finish(withdrawnBy)
        deps.arrivalRefusal(nonce)?.let { return refusedAtArrival(it, tries) }
        // Not arrived: withdraw OUR ask only. If it was already consumed, the provider is mid-swap: wait for it (bounded), never kill.
        if (handshake.cancel(token)) return counted(tries, Outcome.TIMED_OUT)
        val swapped = deps.waitUntil(SWAP_WAIT_MS, { deps.arrivalRefusal(nonce) != null || deps.arrivalEnded(nonce) }) { deps.successorArrived() }
        if (swapped) return finish(Outcome.CONSUMED_THEN_ARRIVED)
        deps.arrivalRefusal(nonce)?.let { return refusedAtArrival(it, tries) }
        return counted(tries, Outcome.CONSUMED_NOT_ARRIVED)
    }

    /**
     * The arrival consumed the nonce and then refused (r2 M1, design §2.4): the call was answered, a recording runs, a start is in progress. Those are
     * system acts, never a failed try; only an old recorder that could not be ended is counted.
     */
    private fun refusedAtArrival(why: SuccessorArrival.RefuseWhy, tries: Tries): Outcome =
        if (why == SuccessorArrival.RefuseWhy.OLD_NOT_ENDED) counted(tries, Outcome.REFUSED_AT_ARRIVAL) else finish(Outcome.REFUSED_AT_ARRIVAL)

    /** `HO_CHILD` at the next trigger after an ask: one bounded read of the stale daemon, told once per change; an unreadable read is told as such. */
    private fun noteChild(snap: Snapshot) {
        if (askedPid <= 0 || askedPid != snap.stalePid || !snap.handleAlive) return
        val state = HandoverFacts.childOf(deps.staleChild())
        if (state == lastChild) return
        lastChild = state
        deps.log(Event.Child(state))
    }

    private fun decide(snap: Snapshot, tries: Tries, inFlight: Boolean = inFlightFlag): Decision {
        val phase = deps.phase()
        return SideloadHandoverPolicy.decide(
            SideloadHandoverPolicy.Inputs(
                snap.standaloneMode, snap.recordingStopped, snap.recorderHeld, snap.handleAlive, snap.installedApk, snap.handleApk,
                phase, inFlight, snap.launcherLive, tries, deps.nowElapsed(),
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
        deps.log(Event.Skip(code, if (code == Decision.ANSWERED) deps.lastPhaseReading() else null))
    }

    companion object {
        /** The wait for the successor's arrival (the ask's own bounds are [LEVEL_BOUND_MS] and [TRANSACT_BOUND_MS]). */
        const val ARRIVE_WAIT_MS = 10_000L
        const val SWAP_WAIT_MS = 5_000L
        /** The level read of the ask (a binder call into the stale daemon). */
        const val LEVEL_BOUND_MS = 1_000L
        /** The `handoverToInstalled` transaction: the daemon spawns the child inside it (r2 Kotlin M5). */
        const val TRANSACT_BOUND_MS = 2_000L
        /** The second policy read before the ask (the stale busy read is capped at 500 ms, the rest is in-process). */
        const val RECHECK_MS = 1_000L
        /** The longest a pass can be in flight: the recheck, the ask, the arrival wait and the swap wait. The launcher's wait budget must cover it. */
        const val MAX_IN_FLIGHT_MS = RECHECK_MS + LEVEL_BOUND_MS + TRANSACT_BOUND_MS + ARRIVE_WAIT_MS + SWAP_WAIT_MS
    }
}
