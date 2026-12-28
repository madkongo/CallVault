/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/** Why the reader asks the watch (design §1.3): each kind has its own request, its own limit and its own freshness point. */
internal enum class AskKind { DECISION, RESUME, PREOPEN }

/**
 * The managed-call witness of one sample (design §1.5); each field null = unreadable (or, for the probes, [probed] false = not read). Read only when a
 * rule needs it.
 */
internal class Witness(
    val managed: Boolean?,
    val foreignCallRecorder: Boolean?,
    val voiceCommPlayer: Boolean?,
    /** Which calling package Telecom accepted: `shell`, `root` or `none` (for the always-on line). */
    val pkg: String = "-",
    /** True when the foreign probes were read in this sample (a null in them then means unreadable). */
    val probed: Boolean = false,
    /** False when the app's uid could not be learned: the foreign probes then fail closed (null) and the witness line says so. */
    val appUidKnown: Boolean = true,
    /** Telecom transport failures in this process so far (design D4): the witness line says ` transport=K` when non-zero. */
    val transports: Int = 0,
)

/** One read of the audio mode: the mode, or null with the throwable when the call failed (so the line can say threw or null). */
internal class ModeReadResult(val mode: Int?, val error: Throwable? = null)

/** One finished read: its stamps are the watch thread's own, taken from the shared clock before and after the binder call. */
internal class ModeSample(val mode: Int?, val threw: Boolean, val witness: Witness?, val startedAtMs: Long, val doneAtMs: Long)

/** What the reader gets back from [ModeWatch.ask]. */
internal sealed class ModeAnswer {
    /** A sample that started at or after the asked point, readable; [state] is what the gate knew after it. */
    class Fresh(
        val verdict: CallModeGate.Verdict,
        val mode: Int,
        val witness: Witness?,
        val startedAtMs: Long,
        val doneAtMs: Long,
        val state: GateState,
    ) : ModeAnswer()

    /** Nothing to decide yet: defer, write nothing. Returned only before the kind's limit. */
    object Pending : ModeAnswer()

    /** `threw`, `null`, `timeout`, `late`, `stuck`, `nothread` or `closed`. */
    class Unreadable(val why: String) : ModeAnswer()
}

/** What [DirectReadLoop] sees of the watch; a fake in its plain tests. */
internal interface ModeWatch {
    /** The reader needs fresh samples about once a second (a run, a dead or kept record, a gate wait), or no longer does. */
    fun demand(on: Boolean)

    /** Never blocks and never takes a monitor. See [DirectModeWatch.ask]. */
    fun ask(kind: AskKind, notBeforeMs: Long, nowMs: Long, askedSinceMs: Long): ModeAnswer

    /** The `doneAt` of the last IN_CALL sample once the call is confirmed ended; null before and after a revoke. */
    val callEndedAtMs: Long?

    /** A W-d' refusal at the pre-open whose sample started at [startedAtMs] (counted once per sample in the witness line). */
    fun noteRefusal(startedAtMs: Long) {}

    /** The gate's up facts for an act at [nowMs], with the blind rule applied (design D3). Never blocks: a read of the published snapshot. */
    fun upFacts(nowMs: Long): UpFacts = UpFacts.NONE
    fun state(): GateState? = null

    /** The reader's last act: the final update of the always-on mode lines, then [close]. */
    fun finish() {}

    fun close() {}
}

/** One read in flight. [state]: 0 running, 1 counted stuck by an asker (CAS), 2 returned (set by the read's own thread). */
internal class ReadTicket(val startedAtMs: Long, val id: Long = NEXT_ID.incrementAndGet()) {
    val state = AtomicInteger(RUNNING)

    companion object {
        const val RUNNING = 0
        const val STUCK = 1
        const val DONE = 2
        private val NEXT_ID = AtomicLong(0)
    }
}

/** What the watch thread publishes, as one immutable object (design §1.4). */
internal class WatchSnapshot(
    val sample: ModeSample?,
    val state: GateState,
    val inFlight: ReadTicket?,
    val slowReads: Int,
    val slowestMs: Long,
    val threwReads: Int,
    val nullReads: Int,
    /** The witness of the first sample that carried one (for the always-on witness line). */
    val firstWitness: Witness?,
    val firstWitnessAtMs: Long,
) {
    companion object {
        val EMPTY = WatchSnapshot(null, GateState(CallModeGate.Verdict.NOT_YET, CallModeGate.whyOf(CallModeGate.Verdict.NOT_YET, null), null, false, 0, null, false, 0, null, null), null, 0, 0L, 0, 0, null, 0L)
    }
}

/** Process-wide cap on reads that sit in a binder call for ever (design §1.4). */
internal interface StuckBudget {
    /** Fewer than [MAX_STUCK] unexpired stuck reads. */
    fun mayStart(nowMs: Long): Boolean

    /** Called only by the asker that won the CAS on [ticket]. */
    fun markStuck(ticket: ReadTicket, nowMs: Long)

    /** Called by the read's thread in its `finally`. */
    fun unmark(ticket: ReadTicket)

    companion object {
        const val MAX_STUCK = 2

        /** Matches the system_server Watchdog: a monitor blocked for 60 s restarts it, which ends every stuck binder call in every client. */
        const val STUCK_EXPIRE_MS = 60_000L
    }
}

/**
 * The count changes only in [markStuck], and on a successful `remove` of an entry (by [unmark], by [markStuck]'s own re-check, or by expiry): so
 * whichever of them removes an entry decrements exactly once, in either order, and the count never goes below 0.
 */
internal class StuckBudgetImpl(
    private val max: Int = StuckBudget.MAX_STUCK,
    private val expireMs: Long = StuckBudget.STUCK_EXPIRE_MS,
) : StuckBudget {
    private val entries = ConcurrentHashMap<Long, Long>()
    private val count = AtomicInteger(0)

    fun stuckCount(): Int = count.get()

    override fun mayStart(nowMs: Long): Boolean {
        for ((id, markedAt) in entries) if (nowMs - markedAt >= expireMs && entries.remove(id) != null) count.decrementAndGet()
        return count.get() < max
    }

    override fun markStuck(ticket: ReadTicket, nowMs: Long) {
        entries[ticket.id] = nowMs
        count.incrementAndGet()
        // The read may have returned (and run its un-count on an entry that was not there yet) before this insert: then nobody else will remove it.
        if (ticket.state.get() == ReadTicket.DONE && entries.remove(ticket.id) != null) count.decrementAndGet()
    }

    override fun unmark(ticket: ReadTicket) {
        if (entries.remove(ticket.id) != null) count.decrementAndGet()
    }
}

/** The real budget: one per process. */
internal object ProcessStuckBudget : StuckBudget by StuckBudgetImpl()

/**
 * The always-on lines of the mode watch, written by the asker (the reader thread) only: the watch thread never writes a file (design §1.4).
 * L5 `direct mode` says the worst thing the reads did; L9 `direct witness` says what the managed-call witness answered first.
 */
internal class ModeLines(private val log: CaptureRecoveryLog) {
    private val timeouts = AtomicInteger(0)
    private val stuckCount = AtomicInteger(0)
    private val noThreadCount = AtomicInteger(0)
    private var lastL5: String? = null
    private var witnessWritten = false
    private val refusals = AtomicInteger(0)
    private var lastRefusalAt = Long.MIN_VALUE
    private var firstWitness: Witness? = null

    private var lastTimeoutSample = Long.MIN_VALUE
    private val watchThrows = AtomicInteger(0)
    @Volatile private var watchDead = false

    fun timeoutWon() { timeouts.incrementAndGet() }

    /** The watch thread ended on a throw (design D9); [died]: it will not be restarted again in this session. A count only: the asker writes the line. */
    fun watchThrew(died: Boolean) {
        watchThrows.incrementAndGet()
        if (died) watchDead = true
    }

    /** A read that completed after the limit of the ask that needed it: counted once per read, so two asks about one slow read say one timeout. */
    @Synchronized
    fun timeoutOnSample(startedAtMs: Long) {
        if (startedAtMs == lastTimeoutSample) return
        lastTimeoutSample = startedAtMs
        timeouts.incrementAndGet()
    }
    fun stuck() { stuckCount.incrementAndGet() }
    fun noThread() { noThreadCount.incrementAndGet() }

    @Synchronized
    fun noteRefusal(startedAtMs: Long) {
        if (startedAtMs == lastRefusalAt) return
        lastRefusalAt = startedAtMs
        refusals.incrementAndGet()
        writeWitness()
    }

    @Synchronized
    fun update(snap: WatchSnapshot, composite: Boolean, demand: Boolean) {
        val w = snap.firstWitness
        if (w != null && !witnessWritten) { witnessWritten = true; firstWitness = w; writeWitness() }
        // Worse words replace milder ones: slow < null/threw < timeout < stuck/nothread; the count is that word's own.
        val candidates = listOf(
            Triple(5, "died", if (watchDead) watchThrows.get() else 0),
            Triple(4, "nothread", noThreadCount.get()),
            Triple(3, "restarted", if (watchDead) 0 else watchThrows.get()),
            Triple(4, "stuck", stuckCount.get()),
            Triple(3, "timeout", timeouts.get()),
            Triple(2, "threw", snap.threwReads),
            Triple(2, "null", snap.nullReads),
            Triple(1, "slow", snap.slowReads),
        ).filter { it.third > 0 }
        val worst = candidates.maxByOrNull { it.first } ?: return
        val text = "read=${worst.second} state=${stateWord(snap, composite, demand)} count=${worst.third} slowestMs=${snap.slowestMs}"
        if (text == lastL5) return
        lastL5 = text
        log.noteKeyed(KEY_MODE, text)
    }

    private fun writeWitness() {
        val w = firstWitness ?: return
        fun tri(v: Boolean?, read: Boolean) = if (!read) "-" else v?.toString() ?: "null"
        log.noteKeyed(
            KEY_WITNESS,
            "managed=${w.managed?.toString() ?: "null"} pkg=${w.pkg} foreign=${tri(w.foreignCallRecorder, w.probed)} " +
                "vcPlayer=${tri(w.voiceCommPlayer, w.probed)} refusals=${refusals.get()}" + (if (w.probed && !w.appUidKnown) " appUid=unknown" else "") +
                if (w.transports > 0) " transport=${w.transports}" else "",
        )
    }

    companion object {
        const val KEY_MODE = "direct mode"
        const val KEY_WITNESS = "direct witness"

        fun stateWord(snap: WatchSnapshot, composite: Boolean, demand: Boolean): String = when {
            snap.sample == null -> "start"
            snap.state.verdict == CallModeGate.Verdict.ENDED -> "ended"
            snap.state.verdict == CallModeGate.Verdict.ENDING -> "ending"
            demand -> "demand"
            composite -> "composite"
            else -> "pre-call"
        }
    }
}

/**
 * Reads the audio mode (and, only when a rule needs it, the managed-call witness) off the reader's thread, and tells the reader what the gate
 * made of it (BabApps #569 r4, design §1). One per direct capture, started before the encode and read threads.
 *
 * **Who reads, and when:** one daemon thread (`direct-capture-mode`) reads at most one thing at a time; the schedule per state is in [periodMs]
 * (design §1.2). The reader never waits for it: [ask] answers from the last published snapshot, [AskKind] by kind, and says
 * [ModeAnswer.Pending] only before the kind's limit. **The asker owns the deadline:** a publish never clears or extends it.
 *
 * **Freshness:** a decision keeps its decision point until a read that STARTED after it completes, however long that read takes ([AskKind.DECISION]);
 * a pre-open or a resume accepts only a read that completes within its limit.
 *
 * **Threading:** the watch thread is the only writer of the snapshot; the reader only reads it (an [AtomicReference]), sets request times
 * (an [AtomicLong] per kind) and unparks the thread; there is no monitor. The thread never writes a file; the asker writes the lines.
 * `close` interrupts the thread and never joins it: a thread in a binder call cannot be ended, and it must never delay a stop.
 */
internal class DirectModeWatch(
    private val readMode: () -> ModeReadResult,
    private val readWitness: (needForeign: Boolean) -> Witness,
    /** The ONE clock: the same one the reader uses. */
    private val clock: () -> Long,
    private val hasComposite: Boolean,
    private val log: CaptureRecoveryLog,
    private val budget: StuckBudget = ProcessStuckBudget,
    /** True in tests: no thread; the test calls [step]. */
    private val manual: Boolean = false,
) : ModeWatch {

    private val snapshot = AtomicReference(WatchSnapshot.EMPTY)
    private val requests = Array(AskKind.entries.size) { AtomicLong(Long.MIN_VALUE) }
    @Volatile private var demandOn = false
    private val closed = AtomicBoolean(false)
    private val thread = AtomicReference<Thread?>(null)
    @Volatile private var lastStartAttemptMs = Long.MIN_VALUE
    @Volatile private var lastStartFailure: String? = null
    private val lines = ModeLines(log)
    private val watchDeaths = AtomicInteger(0)

    /** Set after the watch thread threw more than [WATCH_RESTARTS_MAX] times: no more threads in this session, every ask answers `died` (design D9). */
    @Volatile private var died = false

    // Watch-thread state (manual tests: the test thread).
    private val gate = CallModeGate(hasComposite)
    private var firstReadMs: Long? = null
    private var endedSinceMs: Long? = null

    override val callEndedAtMs: Long? get() = snapshot.get().state.callEndedAtMs

    override fun state(): GateState {
        ensureThread(clock())
        return snapshot.get().state
    }

    internal fun snapshotForTest(): WatchSnapshot = snapshot.get()

    /**
     * The blind rule (design D3, r6 H1): with no fresh sample at the act (the watch [died], or the latest sample started more than
     * [CallModeGate.MAX_READ_GAP_MS] before it), the time since the last UP or MAYBE sample counts as MAYBE, so L advances to [nowMs]. The one
     * exception is a down span still open (the last sample said the call went down): L stays frozen and the drop stands.
     */
    override fun upFacts(nowMs: Long): UpFacts {
        val snap = snapshot.get()
        val up = snap.state.up
        val l = up.lastUpMs ?: return up
        val s = snap.sample
        val blind = died || s == null || nowMs - s.startedAtMs > CallModeGate.MAX_READ_GAP_MS
        if (!blind || snap.state.lastClass == SampleClass.DOWN) return up
        return UpFacts(maxOf(l, nowMs), up.firstInCallMs, up.upCount, up.upEvidence, blind = true)
    }

    override fun demand(on: Boolean) {
        demandOn = on
        if (!on) return
        ensureThread(clock()) // a thread that ended on a throw is started again here too (design D9)
        wake()
    }

    override fun noteRefusal(startedAtMs: Long) = lines.noteRefusal(startedAtMs)

    /** Starts the thread if the budget allows; otherwise asks answer `stuck` until it does. A no-op for a manual watch. */
    fun start() { ensureThread(clock()) }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        thread.get()?.interrupt()
        wake()
    }

    override fun finish() {
        lines.update(snapshot.get(), hasComposite, demandOn)
        close()
    }

    override fun ask(kind: AskKind, notBeforeMs: Long, nowMs: Long, askedSinceMs: Long): ModeAnswer {
        if (closed.get()) return ModeAnswer.Unreadable("closed")
        if (died) { lines.update(snapshot.get(), hasComposite, demandOn); return ModeAnswer.Unreadable("died") }
        requests[kind.ordinal].accumulateAndGet(notBeforeMs) { a, b -> maxOf(a, b) }
        val noThread = ensureThread(nowMs)
        wake()
        val snap = snapshot.get()
        val s = snap.sample
        if (s != null && s.startedAtMs >= notBeforeMs) {
            lines.update(snap, hasComposite, demandOn)
            // A pre-open or a resume rests on the mode at some instant inside the read: a read that completed after the limit is a stale basis.
            if (kind != AskKind.DECISION && s.doneAtMs - askedSinceMs > limitOf(kind)) { lines.timeoutOnSample(s.startedAtMs); return ModeAnswer.Unreadable("timeout") }
            val mode = s.mode ?: return ModeAnswer.Unreadable(if (s.threw) "threw" else "null")
            return ModeAnswer.Fresh(snap.state.verdict, mode, s.witness, s.startedAtMs, s.doneAtMs, snap.state)
        }
        val inFlight = snap.inFlight
        if (inFlight != null && nowMs - inFlight.startedAtMs >= DECISION_LIMIT_MS && inFlight.state.compareAndSet(ReadTicket.RUNNING, ReadTicket.STUCK)) {
            // Only the CAS winner counts this read, and it writes the line: the thread that is stuck can write nothing.
            budget.markStuck(inFlight, nowMs)
            lines.timeoutWon()
        }
        lines.update(snap, hasComposite, demandOn)
        if (noThread != null) return ModeAnswer.Unreadable(noThread)
        if (nowMs - askedSinceMs >= limitOf(kind)) return ModeAnswer.Unreadable(if (inFlight != null) "timeout" else "late")
        return ModeAnswer.Pending
    }

    private fun limitOf(kind: AskKind): Long = when (kind) {
        AskKind.DECISION -> DECISION_LIMIT_MS
        AskKind.RESUME -> RESUME_LIMIT_MS
        AskKind.PREOPEN -> PREOPEN_LIMIT_MS
    }

    // ---- the thread ----

    /** Null when a thread runs (or this watch is manual); otherwise why there is none: `stuck` or `nothread`. */
    private fun ensureThread(nowMs: Long): String? {
        if (manual || thread.get() != null) return null
        if (closed.get()) return null
        if (died) return "died"
        // A thread that could not be created is retried at most once per DEMAND_PERIOD_MS; a full budget is re-checked on every ask (it is a few map reads).
        if (lastStartFailure == "nothread" && nowMs - lastStartAttemptMs < DEMAND_PERIOD_MS) return lastStartFailure
        lastStartAttemptMs = nowMs
        if (!budget.mayStart(nowMs)) { if (lastStartFailure != "stuck") lines.stuck(); lastStartFailure = "stuck"; return "stuck" }
        val t = Thread({ runLoop() }, THREAD_NAME).apply { isDaemon = true }
        if (!thread.compareAndSet(null, t)) return null
        try {
            t.start()
        } catch (e: Throwable) { // includes OutOfMemoryError: pthread_create failed
            thread.compareAndSet(t, null)
            lastStartFailure = "nothread"
            lines.noThread()
            return "nothread"
        }
        lastStartFailure = null
        return null
    }

    private fun runLoop() {
        try {
            while (!closed.get()) {
                val now = clock()
                val next = step(now)
                val waitMs = if (next == Long.MAX_VALUE) IDLE_PARK_MS else (next - now).coerceIn(0L, IDLE_PARK_MS)
                if (waitMs > 0L) LockSupport.parkNanos(this, waitMs * 1_000_000L)
            }
        } catch (t: Throwable) {
            threadThrew()
        }
    }

    /**
     * The watch thread threw (design D9): it ends here, never through the process's default handler. It is counted (the reader's next ask writes
     * L5 `read=restarted`), a read it left in flight is cleared, and the next call into the watch starts a new thread, at most [WATCH_RESTARTS_MAX]
     * times a session; past that the watch is [died] for good and every ask answers `died` (decisions then keep the record).
     */
    private fun threadThrew() {
        if (watchDeaths.incrementAndGet() > WATCH_RESTARTS_MAX) died = true
        lines.watchThrew(died)
        val s = snapshot.get()
        if (s.inFlight != null) {
            snapshot.set(WatchSnapshot(s.sample, s.state, null, s.slowReads, s.slowestMs, s.threwReads, s.nullReads, s.firstWitness, s.firstWitnessAtMs))
        }
        thread.compareAndSet(Thread.currentThread(), null)
    }

    private fun wake() { thread.get()?.let { LockSupport.unpark(it) } }

    /** One pass: reads if one is due, publishes, and returns when the next read is due ([Long.MAX_VALUE] = none until an ask). */
    fun step(nowMs: Long): Long {
        if (closed.get()) return Long.MAX_VALUE
        val due = dueAt(snapshot.get(), nowMs)
        if (nowMs < due) return due
        readOnce()
        return dueAt(snapshot.get(), clock())
    }

    private fun dueAt(snap: WatchSnapshot, nowMs: Long): Long {
        val last = snap.sample ?: return nowMs
        val requested = requests.any { it.get() > last.startedAtMs }
        val requestDue = if (requested) last.startedAtMs + MIN_SPACING_MS else Long.MAX_VALUE
        val periodDue = periodMs(snap, nowMs)?.let { last.startedAtMs + it } ?: Long.MAX_VALUE
        return minOf(requestDue, periodDue)
    }

    /** How often to read with nobody asking (design §1.2); null = not at all. */
    private fun periodMs(snap: WatchSnapshot, nowMs: Long): Long? {
        val verdict = snap.state.verdict
        if (verdict == CallModeGate.Verdict.ENDED) {
            val since = endedSinceMs ?: nowMs
            return if (demandOn && nowMs - since < ENDED_FAST_MS) DEMAND_PERIOD_MS else ENDED_PROBE_MS
        }
        if (demandOn || verdict == CallModeGate.Verdict.ENDING) return DEMAND_PERIOD_MS
        if (hasComposite) return DEMAND_PERIOD_MS
        val first = firstReadMs ?: return PRE_CALL_PERIOD_MS
        if (!snap.state.inCallSeen && nowMs - first < PRE_CALL_WINDOW_MS) return PRE_CALL_PERIOD_MS
        return null
    }

    private fun readOnce() {
        val before = snapshot.get()
        val startedAt = clock()
        if (firstReadMs == null) firstReadMs = startedAt
        val ticket = ReadTicket(startedAt)
        snapshot.set(WatchSnapshot(before.sample, before.state, ticket, before.slowReads, before.slowestMs, before.threwReads, before.nullReads, before.firstWitness, before.firstWitnessAtMs))
        var mode: Int? = null
        var threw = false
        var witness: Witness? = null
        try {
            val r = try { readMode() } catch (t: Throwable) { ModeReadResult(null, t) }
            mode = r.mode
            threw = r.mode == null && r.error != null
            val preopenPending = requests[AskKind.PREOPEN.ordinal].get() > (before.sample?.startedAtMs ?: Long.MIN_VALUE)
            val need = gate.needs(mode, startedAt, preopenPending, demandOn)
            if (need.managed) witness = try { readWitness(need.foreign) } catch (t: Throwable) { Witness(null, null, null, "-", probed = need.foreign) }
        } finally {
            val prev = ticket.state.getAndSet(ReadTicket.DONE)
            if (prev == ReadTicket.STUCK) budget.unmark(ticket)
        }
        // A read that completes after close never reaches the gate.
        if (closed.get()) return
        val doneAt = clock()
        val sample = ModeSample(mode, threw, witness, startedAt, doneAt)
        val state = gate.observe(sample)
        if (state.verdict == CallModeGate.Verdict.ENDED) { if (endedSinceMs == null) endedSinceMs = doneAt } else endedSinceMs = null
        val took = doneAt - startedAt
        val first = before.firstWitness ?: witness
        snapshot.set(
            WatchSnapshot(
                sample, state, null,
                before.slowReads + if (took >= SLOW_READ_MS) 1 else 0,
                maxOf(before.slowestMs, took),
                before.threwReads + if (mode == null && threw) 1 else 0,
                before.nullReads + if (mode == null && !threw) 1 else 0,
                first, if (before.firstWitness == null && witness != null) startedAt else before.firstWitnessAtMs,
            ),
        )
    }

    companion object {
        const val THREAD_NAME = "direct-capture-mode"
        const val DECISION_LIMIT_MS = 3_000L
        const val RESUME_LIMIT_MS = 3_000L
        const val PREOPEN_LIMIT_MS = 4_500L
        const val MIN_SPACING_MS = 250L
        const val DEMAND_PERIOD_MS = 1_000L
        const val PRE_CALL_PERIOD_MS = 2_000L
        const val PRE_CALL_WINDOW_MS = 120_000L
        const val ENDED_FAST_MS = 35_000L
        const val ENDED_PROBE_MS = 10_000L
        const val SLOW_READ_MS = 300L
        const val RESUME_SLACK_MS = 1_000L

        /** A watch thread that throws is started again at most this many times a session (design D9). */
        const val WATCH_RESTARTS_MAX = 2

        /** Every park is timed: the thread looks again at least this often. */
        private const val IDLE_PARK_MS = 1_000L
    }
}
