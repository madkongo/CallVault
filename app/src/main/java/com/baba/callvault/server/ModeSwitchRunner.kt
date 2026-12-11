/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.server

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.SwitchLog
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SwitchLines

/** What the switch dialog shows (W3-G05 §2.1, §14.2). Immutable; every value carries the `id` of the switch it belongs to. */
sealed class SwitchState {
    abstract val id: Long
    abstract val target: PrivilegedMode

    data class Running(override val id: Long, override val target: PrivilegedMode) : SwitchState()
    data class AskingNotPaired(override val id: Long, override val target: PrivilegedMode) : SwitchState()

    /** The target did not come up and the source was put back (§14.2). [sourceUp]: the restored recorder answered. */
    data class AskingAfterFailure(
        override val id: Long,
        override val target: PrivilegedMode,
        val source: PrivilegedMode,
        val cause: SwitchCause,
        val sourceUp: Boolean,
    ) : SwitchState()

    data class Finished(override val id: Long, override val target: PrivilegedMode, val outcome: SwitchOutcome) : SwitchState()
}

/** The buttons of [SwitchState.AskingAfterFailure] (§14.2). Back, dismiss and leaving the screen are [KEEP]. */
enum class AfterFailureChoice { KEEP, TRY_AGAIN, USE_ANYWAY }

/**
 * Where the transaction is (§15.1, §16.2). Each phase's bound, lock waits included, renews the lease when the phase begins. RETIRING
 * (r2, Kotlin L2): the teardown's recording check at the act has passed and the old host is being ended.
 */
enum class SwitchPhase { IDLE, GATE, TEARDOWN, RETIRING, BRING_UP, VOIP, RESTORE_TEARDOWN, RESTORE_BRING_UP }

/** What a Shizuku delivery gets (§15.1, §16.3, carry MED-4 as decided in the brief). */
enum class DeliveryVerdict { ACCEPT, REFUSE_KEEP, REFUSE_REMOVE }

/**
 * Owns the privileged-mode switch for the whole process (W3-G05 §2.1, N2-039): one transaction at a time, on a process-owned job that
 * no screen can cancel, its state in one [StateFlow] that every screen reads, so a rotation neither drops the dialog nor frees the
 * toggle. The transaction holds [switchLock] from the gate to the end of the restore, and releases it in `finally`, before any
 * question is asked (§14.2, M5).
 */
object ModeSwitchRunner {

    private const val TAG = "CV:ModeSwitch"

    /**
     * 📐 Per-phase bounds (§16.2), each with a stated margin (r2, Kotlin L4) so a step that ends at its own worst case does not lose the
     * lease a moment before it finishes:
     * - GATE: the 1.5 s isRecording bound + 1 s margin (the call-state reads, the slot queue);
     * - TEARDOWN: 40 s lock + 2 × 3 s destroy + 5 s teardown wait = 51 s (brief), + 4 s margin (keep-alive stop, reads, the pid clear).
     */
    private const val GATE_MARGIN_MS = 1_000L
    private const val TEARDOWN_MARGIN_MS = 4_000L
    internal const val GATE_BOUND_MS = ModeSwitchGate.IS_RECORDING_CAP_MS + GATE_MARGIN_MS
    internal const val TEARDOWN_BOUND_MS = 51_000L + TEARDOWN_MARGIN_MS
    internal const val SHIZUKU_BRING_UP_BOUND_MS = 95_000L
    internal val BUILTIN_BRING_UP_BOUND_MS =
        com.baba.callvault.services.recording.PairingProbe.MAX_RUN_MS + 1_000L + SwitchBringUp.BUILTIN_WAIT_MS
    /** The VoIP arm's own cap (§15.2). */
    internal const val VOIP_CAP_MS = 5_000L

    /** The VOIP phase: the cap, one short wait and retry when the slot is still held (r2, L3), and a 1.5 s margin. */
    internal const val VOIP_BOUND_MS = VOIP_CAP_MS + SwitchBringUp.VOIP_BUSY_WAIT_MS + 1_500L

    private val switchLock = ReentrantLock()
    private val ids = AtomicLong(0)

    private val _state = MutableStateFlow<SwitchState?>(null)
    val state: StateFlow<SwitchState?> = _state.asStateFlow()

    /**
     * Where the transaction is, as ONE immutable value behind one volatile (r2, Kotlin L1), so a reader never pairs one phase with
     * another phase's heading. [endsIn]: the mode the current phase heads to (the target, or during a restore the source; MED-4).
     * [until]: the lease (§15.2, §16.2); a switch counts as running only while it is in the future, 0 = none.
     */
    private data class Lease(val phase: SwitchPhase, val endsIn: PrivilegedMode?, val until: Long)

    private val NO_LEASE = Lease(SwitchPhase.IDLE, null, 0L)

    @Volatile private var lease = NO_LEASE

    /** Test seams: the job runner and the clock. Production: the process dispatcher (threading-policy.md "Process") and uptime. */
    @Volatile internal var execute: (Runnable) -> Unit = { Dispatchers.IO.asExecutor().execute(it) }
    @Volatile internal var clock: () -> Long = { SystemClock.elapsedRealtime() }

    fun isSwitchRunning(now: Long = clock()): Boolean = now < lease.until

    /**
     * Sweep M1: a keep-alive start skipped for the lease is a debt, paid once by the transaction at its end, on every exit (gate,
     * pre-flight, abort, restore, done, throw). Set by the skip BEFORE it re-reads the lease, so a skip racing the transaction's end is
     * either seen by the end or starts the keep-alive itself. Cleared by any switch-owned start. Never a queued retry (r2, Kotlin L5).
     */
    private val keepAliveStartOwed = java.util.concurrent.atomic.AtomicBoolean(false)

    internal fun oweKeepAliveStart() = keepAliveStartOwed.set(true)
    internal fun keepAliveStartPaid() = keepAliveStartOwed.set(false)
    internal fun takeOwedKeepAliveStart(): Boolean = keepAliveStartOwed.getAndSet(false)

    /**
     * Sweep M1: the one place a skipped keep-alive start is made up, shared by both ends of a switch: the transaction's end (every exit
     * of [SwitchTransaction.runLocked]) and a job that could not be started ([start]'s catch). Never throws (Kotlin r1 LOW 1): what
     * follows, `publish` or the lease reset, must always run. A refusal by Android queues the usual retry inside `start`.
     */
    internal fun payOwedKeepAliveStart(context: Context, id: Long) {
        if (!takeOwedKeepAliveStart()) return
        runCatching {
            SwitchLog.line(context, SafeLine.of(SwitchLines.SW_RUN_OWED_START, Arg.seq(id.toInt())))
            com.baba.callvault.services.recording.DaemonKeepAliveService.start(context, fromSwitch = true)
        }.onFailure { t ->
            runCatching { SwitchLog.line(context, SafeLine.of(SwitchLines.SW_RUN_OWED_THREW, Arg.seq(id.toInt()), Arg.cls(t))) }
        }
    }

    /** When the current lease ends, for the dialog's display-only "taking too long" (§15.2, §16.2). 0 = none. */
    val leaseEndsAt: Long get() = lease.until

    internal fun holdsLock(): Boolean = switchLock.isHeldByCurrentThread

    /**
     * MED-4 (brief, decided): while a switch runs, a Shizuku delivery is judged against the mode the transaction ends in. Ends in
     * built-in → refused and removed. Ends in Shizuku → only the new host, after the teardown: refused without remove in GATE and
     * TEARDOWN (the switch's own clean-slate removal follows), judged by the saved mode in the bring-up phases. With no switch
     * running: the saved mode; unreadable → refused without remove (§15.1).
     */
    fun shizukuDeliveryVerdict(savedModeShizuku: Boolean?, now: Long = clock()): DeliveryVerdict {
        val running = runningView(now)
        if (running != null) {
            if (!running.second.needsShizuku) {
                // r2 (Kotlin L2): before the teardown's recording check at the act, the delivery may be a host that records. It is
                // judged by the saved mode (still Shizuku) and held, so the act reads it; from the act on it is refused and removed.
                if (running.first !in BEFORE_THE_ACT) return DeliveryVerdict.REFUSE_REMOVE
            } else if (running.first !in BRING_UP_PHASES) {
                return DeliveryVerdict.REFUSE_KEEP
            }
        }
        return when (savedModeShizuku) {
            true -> DeliveryVerdict.ACCEPT
            false -> DeliveryVerdict.REFUSE_REMOVE
            null -> DeliveryVerdict.REFUSE_KEEP
        }
    }

    /** The built-in daemon's mirror (C107 extended to the target): null = no switch running, judge by the saved mode as today. */
    fun standaloneDeliveryAllowed(now: Long = clock()): Boolean? {
        val running = runningView(now) ?: return null
        return !running.second.needsShizuku && running.first in BRING_UP_PHASES
    }

    /** For the refused-delivery line: the phase and where the transaction is heading, or "no switch running". Codes only. */
    fun describeForDeliveryLine(now: Long = clock()): SafeLine =
        runningView(now)?.let { SafeLine.of(SwitchLines.SW_DELIVERY_PHASE, Arg.code(it.first), Arg.code(it.second)) } ?: SafeLine.of(SwitchLines.SW_DELIVERY_NONE)

    fun describeForDelivery(now: Long = clock()): String = describeForDeliveryLine(now).render()

    private val BRING_UP_PHASES = setOf(SwitchPhase.BRING_UP, SwitchPhase.VOIP, SwitchPhase.RESTORE_BRING_UP)
    private val BEFORE_THE_ACT = setOf(SwitchPhase.GATE, SwitchPhase.TEARDOWN)

    private fun runningView(now: Long): Pair<SwitchPhase, PrivilegedMode>? {
        val l = lease
        val e = l.endsIn
        if (l.phase == SwitchPhase.IDLE || e == null || now >= l.until) return null
        return l.phase to e
    }

    /** Starts the phase and renews the lease by that phase's own bound (§16.2). Says so once if the last phase ran past its lease. */
    internal fun enterPhase(context: Context, id: Long, next: SwitchPhase, heading: PrivilegedMode, boundMs: Long) {
        val now = clock()
        val before = lease
        if (before.until in 1..now) SwitchLog.line(context, SafeLine.of(SwitchLines.SW_RUN_PAST_BOUND, Arg.seq(id.toInt()), Arg.code(before.phase)))
        lease = Lease(next, heading, now + boundMs)
    }

    /**
     * After an abort at the teardown (r2, L4): deliveries go back to the saved mode at once, which is still the old one, instead of being
     * judged against the target the switch gave up. The lease stays, so other keep-alive starts wait for the switch's own.
     */
    internal fun stopJudgingDeliveries() {
        lease = lease.copy(phase = SwitchPhase.IDLE, endsIn = null)
    }

    /**
     * Starts a switch to [target]. False while another one is Running (one line, nothing started). An Asking state is not running:
     * no lock is held and no thread waits while a question is open (§14.2, M5), so a new request replaces it.
     */
    fun request(context: Context, target: PrivilegedMode): Boolean =
        start(context.applicationContext ?: context, ids.incrementAndGet(), target, rollbackAllowed = true, pairingAnswered = false)

    /** Who asked, for the setup journal's mode-change line: the first frame outside the switch code, read on the caller's thread. */
    private fun triggerHere(): String = com.baba.callvault.utils.SetupSnapshot.triggerOf(
        Throwable().stackTrace.filterNot { it.className.startsWith("com.baba.callvault.server.ModeSwitch") }.toTypedArray()
    )

    private fun start(app: Context, id: Long, target: PrivilegedMode, rollbackAllowed: Boolean, pairingAnswered: Boolean): Boolean {
        val trigger = triggerHere()
        synchronized(this) {
            val now = _state.value
            if (now is SwitchState.Running) {
                SwitchLog.line(app, SafeLine.of(SwitchLines.SW_RUN_REFUSED_RUNNING, Arg.seq(now.id.toInt())))
                return false
            }
            _state.value = SwitchState.Running(id, target)
            lease = Lease(SwitchPhase.IDLE, null, clock() + GATE_BOUND_MS)
        }
        try {
            execute(Runnable { SwitchTransaction(app, id, target, rollbackAllowed, pairingAnswered, trigger).runLocked() })
        } catch (t: Throwable) {
            // r2 (Kotlin L6): a job that never started must not leave the toggle disabled and the keep-alive held back.
            // Round 2 (rv-g05b-r1 G-M1): a start skipped in this window is made up first, while the lease still holds others back.
            payOwedKeepAliveStart(app, id)
            synchronized(this) {
                if ((_state.value as? SwitchState.Running)?.id == id) _state.value = null
                lease = NO_LEASE
            }
            SwitchLog.line(app, SafeLine.of(SwitchLines.SW_RUN_NOT_STARTED, Arg.seq(id.toInt()), Arg.cls(t)))
            return false
        }
        return true
    }

    /** Clears a [SwitchState.Finished] or a [SwitchState.AskingAfterFailure] (KEEP) only when it is the one shown for [id]. */
    fun acknowledge(id: Long) {
        synchronized(this) {
            val now = _state.value ?: return
            if (now.id == id && now !is SwitchState.Running) _state.value = null
        }
    }

    /** §2.3: the unpaired-built-in question. Stay (or dismiss) changes nothing; Switch anyway runs this id again, no restore. */
    fun answerNotPaired(context: Context, id: Long, proceed: Boolean) {
        val asked = _state.value as? SwitchState.AskingNotPaired ?: return
        if (asked.id != id) return
        if (!proceed) { acknowledge(id); return }
        start(context.applicationContext ?: context, id, asked.target, rollbackAllowed = false, pairingAnswered = true)
    }

    /** §14.2's three buttons. An answer to an older id is ignored. */
    fun answerAfterFailure(context: Context, id: Long, choice: AfterFailureChoice) {
        val asked = _state.value as? SwitchState.AskingAfterFailure ?: return
        if (asked.id != id) return
        val app = context.applicationContext ?: context
        when (choice) {
            AfterFailureChoice.KEEP -> acknowledge(id)
            AfterFailureChoice.TRY_AGAIN -> start(app, ids.incrementAndGet(), asked.target, rollbackAllowed = true, pairingAnswered = false)
            AfterFailureChoice.USE_ANYWAY -> start(app, ids.incrementAndGet(), asked.target, rollbackAllowed = false, pairingAnswered = true)
        }
    }

    internal fun publish(state: SwitchState) {
        synchronized(this) { _state.value = state }
    }

    /** Runs [block] holding the switch lock, for the transaction and for tests that call [RecorderBackend.switchTo] directly. */
    internal fun <T> underSwitchLock(block: () -> T): T {
        switchLock.lock()
        try {
            return block()
        } finally {
            lease = NO_LEASE
            switchLock.unlock()
        }
    }

    internal fun resetForTest() {
        synchronized(this) { _state.value = null }
        lease = NO_LEASE
        keepAliveStartOwed.set(false)
        execute = { Dispatchers.IO.asExecutor().execute(it) }
        clock = { SystemClock.elapsedRealtime() }
    }

    internal fun log(msg: String) = AppLogger.i(TAG, msg)
}

/** The saved mode, never throwing: null when it cannot be read. */
internal fun savedMode(context: Context): PrivilegedMode? = runCatching { AppPreferences(context).getPrivilegedMode() }.getOrNull()
