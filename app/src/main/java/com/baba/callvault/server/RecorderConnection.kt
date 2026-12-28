/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context
import android.os.IBinder
import android.os.SystemClock
import com.baba.callvault.utils.SetupJournal
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallEndLines
import com.baba.callvault.utils.safelog.templates.SetupLines
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * CallVault Plan 5, Task 3 — PRODUCTION app-side connection holder.
 *
 * Process-wide singleton holding the privileged daemon's [IRecorderService] after it is delivered
 * to [RecorderBinderProvider]. The provider runs on a binder thread and stores the interface here;
 * the recording layer (wired in a LATER task) reads [service] from a background thread to drive the
 * command channel (`service.startRecording(...)` etc.).
 *
 * Mirrors Shizuku's `Shizuku.onBinderReceived` / `Shizuku.getBinder` static holder pattern and the
 * proven spike holder (persistserver/RecorderBinderDebugHolder.kt), upgraded to the production
 * [IRecorderService] interface with a [DeathRecipient] hook the provider links so the holder clears
 * when the daemon dies.
 */
object RecorderConnection {

    /** The daemon-side interface, set by the provider on `sendBinder`, cleared on binder death. */
    private val holder = java.util.concurrent.atomic.AtomicReference<IRecorderService?>(null)

    /** Backed by an [java.util.concurrent.atomic.AtomicReference]: every writer swaps through it, so [clearIfCurrent] is a real compare-and-set. */
    val service: IRecorderService?
        get() = holder.get()

    /** True once a binder has been received and is (was) alive. Cleared by [onBinderDied]. */
    val isConnected: Boolean
        get() = service != null

    private val _connected = MutableStateFlow(false)

    /**
     * [isConnected] as something a screen can follow (review C24): Home's "Needs Wi-Fi to record" card was read once
     * and stayed over a recorder that had connected since. Set wherever [service] changes; the single-slot hooks
     * below stay for the keep-alive.
     */
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    /**
     * [IBinder.DeathRecipient] the provider links against the received binder so this holder clears
     * itself when the daemon process dies — callers then see a disconnected channel instead of a
     * [android.os.DeadObjectException] surprise on the next transaction.
     */
    val deathRecipient: IBinder.DeathRecipient = IBinder.DeathRecipient {
        SetupLog.w(SetupTag.RECORDER_CONN, SafeLine.of(SetupLines.RC_BINDER_DIED))
        onBinderDied()
    }

    /** The pid that delivered a binder, kept with that binder (W3-G13 §3.4): valid only while the held binder is the same one. */
    private class HostPid(val binder: IBinder, val pid: Int)

    private val hostPidRef = java.util.concurrent.atomic.AtomicReference<HostPid?>(null)

    /**
     * The pid of the held recorder, or null when unknown (a Shizuku host not asked yet, an older delivery) or when the held binder is not
     * the one the pid was recorded for. Cleared with the binder: a binder dropped by [forceClear], [clearIfCurrent] or a death no longer
     * matches [holder], so a stale pid is never read (W3-G13 §17.0 "forceClear drops Held.hostPid together with the binder").
     */
    fun hostPid(): Int? {
        val held = holder.get()?.asBinder() ?: return null
        val rec = hostPidRef.get() ?: return null
        return rec.pid.takeIf { rec.binder === held }
    }

    /** True when a recorder is held, answers a ping, and was delivered by a process other than [callingPid] (the held-pid rule, §17.2). */
    fun heldAliveFromOtherPid(callingPid: Int): Boolean {
        val held = holder.get()?.asBinder() ?: return false
        if (!runCatching { held.pingBinder() }.getOrDefault(false)) return false
        val pid = hostPid() ?: return false
        return pid != callingPid
    }

    /** Records the pid of the Shizuku-hosted recorder, asked of it by the bounded pre-probe (§3.4). Ignored when [service] is not held. */
    fun noteHostPid(service: IRecorderService, pid: Int) {
        val binder = service.asBinder()
        // A delivery already recorded the calling pid of a standalone recorder; the dump only fills the unknown (a Shizuku host).
        if (holder.get()?.asBinder() === binder && hostPidRef.get()?.binder !== binder) hostPidRef.set(HostPid(binder, pid))
    }

    /**
     * A death recipient for ONE delivered binder, remembering its pid (M2). The shared [deathRecipient] cannot say which recorder
     * died, so the fallback record is cleared only by the recipient whose pid IS the recorded one.
     */
    fun deathRecipientFor(pid: Int): IBinder.DeathRecipient = IBinder.DeathRecipient {
        deathRecipient.binderDied()
        runCatching { onPidDied?.invoke(pid) }
    }

    internal fun forgetHostPidForTest() {
        hostPidRef.set(null)
    }

    /** Told the pid of a delivered recorder that died; set by the provider, which has a context ([RecorderTrustStore.clearChannelFailedIfPid]). */
    @Volatile
    var onPidDied: ((Int) -> Unit)? = null

    /** Set by the provider after wrapping the received binder. */
    fun onBinderReceived(service: IRecorderService, hostPid: Int? = null) {
        holder.set(service)
        hostPidRef.set(hostPid?.let { HostPid(service.asBinder(), it) })
        _connected.value = true
        SpareMemory.shared.reset()
        // G06-D: a recorder is up, so this recorder's lifetime starts and a Shizuku no-binder streak is over (a hand-over counts too).
        com.baba.callvault.services.recording.DeathStreakLine.shared.onRecorderUp(service.asBinder(), android.os.SystemClock.elapsedRealtime())
        com.baba.callvault.services.recording.ShizukuNoBinderStreak.onBinderArrived()
        SetupLog.i(SetupTag.RECORDER_CONN, SafeLine.of(SetupLines.RC_RECEIVED_BINDER))
        // Setup has demonstrably worked, so the always-on setup journal has nothing left to learn and
        // stops here for good. A healthy phone therefore pays for it exactly once.
        SetupJournal.markSetupSucceeded()
        // A recorder is running, by whichever path it came (connect, hand-over, Shizuku): pairing refusals no longer stand (G04-C, #399).
        runCatching { com.baba.callvault.integrations.adb.PairingProof.onRecorderBinderArrived(com.baba.callvault.integrations.adb.WdLedger.attachedContext()) }
        // The VoIP capture policy lives in the daemon process, so a relaunch loses it. Re-arm on every
        // fresh binder — it must be registered BEFORE a call starts, and there is no later chance.
        // BabApps #562: the arrival is kept as a record, so work that finds no hook yet (a delivery before the application's onCreate) is run
        // when the hook is installed. Whichever of the two comes last runs it, once per delivery.
        try {
            val record = ReadyRecord(service, SystemClock.elapsedRealtime(), SideloadHandover.isArrivingByHandover())
            latestReady.set(record)
            dispatchReady(record, replayed = false)
        } finally {
            // Whatever the ready work did, the delivery is finished: the keep-alive hears of the recorder, and the provider (the caller) goes on to link its death.
            runCatching { onConnected?.invoke() }.onFailure { SetupLog.w(SetupTag.RECORDER_CONN, SafeLine.of(SetupLines.RC_ON_CONNECTED_FAILED, Arg.failure(it))) }
        }
    }

    /**
     * Fired whenever a fresh binder arrives, for the keep-alive's "ready" notification. Without it the
     * notification learned of a recorder brought up by someone else (the app start, the update receiver)
     * only at its next 60 s check, and said "starting up" for a minute after an update while the recorder
     * was ready (OP9, 2026-11-02/03). Runs on the caller's thread, so it must not block.
     */
    @Volatile
    var onConnected: (() -> Unit)? = null

    /**
     * One delivered binder's "ready" (BabApps #562): what the per-binder work needs to know about that delivery. [service] is the recorder the work
     * is for (never read again from the holder, which may hold a newer one by then), [arrivedAt] is its arrival on the elapsed clock, [byHandover] says it
     * came with an update hand-over's nonce (read where the flag is set, around the arm), and [replayed] says the work runs later than the arrival
     * (the hook was not installed yet when it came).
     */
    class ReadyRecord internal constructor(val service: IRecorderService, val arrivedAt: Long, val byHandover: Boolean) {
        /** Null only for a stand-in recorder in a test; a real one always has a binder. */
        internal val binder: IBinder? = service.asBinder()
        internal val handled = java.util.concurrent.atomic.AtomicBoolean(false)

        /** Set once, by the one caller that wins [handled], before the hook runs. */
        @Volatile var replayed: Boolean = false
            internal set
    }

    /** The newest delivery, kept until its work has run once. A dead or replaced one is not cleared: it fails the held-binder check and is skipped. */
    private val latestReady = java.util.concurrent.atomic.AtomicReference<ReadyRecord?>(null)

    /** Where the always-on lines of the ready work are written; set when the hook is installed. A delivery before that has no context to write with. */
    @Volatile private var readyLogContext: Context? = null

    /**
     * The per-binder work, for state the daemon cannot keep across a relaunch (the VoIP arm above all). Runs ONCE per delivery: from the delivery when the
     * hook is installed, or from [installDaemonReadyHook] when the delivery came first. It may run on the delivery's binder thread (inside the swap's write
     * lock) or on a worker, so implementations must not block the former and must not rely on the lock. A throw is caught and told.
     */
    @Volatile
    var onDaemonReady: ((ReadyRecord) -> Unit)? = null

    /**
     * Installs the per-binder [hook] (once, at the application's onCreate) and, when a recorder was delivered before it and its work has not run, hands the
     * replay to [post] (which decides the thread and the moment). The replay and a delivery that races the install run the work exactly once between them.
     */
    fun installDaemonReadyHook(context: Context, hook: (ReadyRecord) -> Unit, post: (() -> Unit) -> Unit) {
        readyLogContext = context.applicationContext
        onDaemonReady = hook
        val parked = latestReady.get()?.takeIf { !it.handled.get() } ?: return
        post { dispatchReady(parked, replayed = true) }
    }

    private fun dispatchReady(record: ReadyRecord, replayed: Boolean) {
        val hook = onDaemonReady ?: return
        // Exactly once per delivery, whoever gets here first.
        if (!record.handled.compareAndSet(false, true)) return
        val ageMs = SystemClock.elapsedRealtime() - record.arrivedAt
        // The binder was replaced or died before its turn: the newer one's own delivery runs its work, and nothing is armed for this one.
        val held = holder.get()
        if (held !== record.service && (record.binder == null || held?.asBinder() !== record.binder)) {
            tellReady(SafeLine.of(CallEndLines.RC_READY_STALE, Arg.ms(ageMs)))
            return
        }
        record.replayed = replayed
        if (replayed) tellReady(SafeLine.of(CallEndLines.RC_READY_REPLAYED, Arg.ms(ageMs), Arg.flag(record.byHandover)))
        try {
            hook(record)
        } catch (t: Throwable) {
            // Never lets the delivery fail: onConnected and the provider's death link come after this. The hook does not suspend, so a
            // CancellationException here is a bounded call that was cancelled inside it, not this thread's own cancellation; an Error is told the same way.
            tellReady(SafeLine.of(CallEndLines.RC_DAEMON_READY_FAILED, Arg.failure(t)))
        }
    }

    private fun tellReady(line: SafeLine) {
        val ctx = readyLogContext ?: com.baba.callvault.integrations.adb.WdLedger.attachedContext()
        if (ctx != null) runCatching { com.baba.callvault.system.diagnostics.CallEndLog.record(ctx, line) }
    }

    internal fun resetReadyForTest() {
        latestReady.set(null)
        readyLogContext = null
    }

    /**
     * Optional hook fired (in addition to clearing [service]) the instant the daemon binder dies, so a
     * watcher (the keep-alive service) can relaunch the daemon RIGHT AWAY instead of waiting for its next
     * poll. Since linkToDeath only fires on genuine process death, this is an authoritative "daemon gone"
     * signal — the fastest possible recovery trigger.
     */
    @Volatile
    var onDeath: (() -> Unit)? = null

    /** Told when a recorder armed as a successor dies soon after; set by the provider, which has a context for the always-on log. */
    @Volatile
    var onSuccessorGone: (() -> Unit)? = null

    /**
     * Cleared when the daemon dies (via [deathRecipient]) so callers observe a stale channel.
     *
     * **Only when the binder we are actually holding is the dead one.** One recipient is linked to every
     * binder we are handed, and a mode switch deliberately kills the previous host - so the OLD binder's
     * death arrives AFTER the new one has already been stored. Clearing unconditionally threw the live
     * recorder away: measured on the OP9, the new ADB daemon connected at 16:15:33.5, the killed Shizuku
     * service's death landed at 16:15:35.2, and the app was left believing it had no recorder while one
     * was running perfectly well.
     */
    fun onBinderDied() {
        // A successor recorder is arriving and the old one was ended on purpose: the replacement is already on its way, and a
        // relaunch from here could end it (GitHub #92).
        if (SuccessorArrival.swapping) {
            SetupLog.i(SetupTag.RECORDER_CONN, SafeLine.of(SetupLines.RC_SUCCESSOR_ARRIVING))
            return
        }
        val heldService = holder.get()
        val current = heldService?.asBinder()
        if (current != null && runCatching { current.isBinderAlive }.getOrDefault(false)) {
            SetupLog.i(SetupTag.RECORDER_CONN, SafeLine.of(SetupLines.RC_KEEPING_CURRENT))
            return
        }
        if (current != null && ArmedSuccessorWatch.shared.diedSoonAfterArm(current)) {
            // Armed as a successor, then gone within a minute: its delivery reply was lost (it exits when not taken) or it crashed.
            // The ordinary death handling below relaunches; this makes the case visible in the always-on log.
            runCatching { onSuccessorGone?.invoke() }
        }
        // Only a death of a recorder this process held is "its recorder died". A cleanup that found nothing to clean
        // (a restarted app's Shizuku stop, 15 ms after its start) used to set the flag, which skipped the wait for a
        // running daemon's hand-over and let the launcher kill a daemon that was recording a call (2026-11-22).
        if (current != null) sawRecorderDie = true
        else SetupLog.i(SetupTag.RECORDER_CONN, SafeLine.of(SetupLines.RC_DEATH_NOT_HELD))
        // Only the recorder that was read above is dropped: one delivered meanwhile stays (compare-and-set, not a plain write).
        if (!holder.compareAndSet(heldService, null)) return
        if (current != null) lastDroppedBinder = current
        _connected.value = false
        runCatching { onDeath?.invoke() }.onFailure { SetupLog.w(SetupTag.RECORDER_CONN, SafeLine.of(SetupLines.RC_ON_DEATH_FAILED, Arg.failure(it))) }
    }

    /**
     * True once the recorder this process held has died. The daemon's start-up hand-over (BabApps item 115) comes
     * once, when our process starts, from the daemon running then; after that one died there is nobody left to
     * send it, so the launcher skips its hand-over wait (review C17).
     */
    @Volatile
    var sawRecorderDie: Boolean = false
        private set

    internal fun resetDeathFlagForTest() {
        sawRecorderDie = false
    }

    /**
     * Drops the held binder even though it is still alive, for the one case where staying attached is
     * worse than detaching: a mode switch whose old recorder refused to die.
     *
     * [onBinderDied] deliberately keeps a live binder, which is right when the death is the *old*
     * host's. It is wrong when the live binder IS the old host: the switch then hands the new mode a
     * recorder belonging to the mode we just left, and every call recorded afterwards silently takes
     * the wrong capture path. Detaching costs at most one extra daemon start — and whichever recorder
     * comes up next clears the other, because `killStaleRecorders` runs on every start.
     */
    /** [reason] is one of [DropReasons]: the line says it through a closed template (BabApps #484 SJ2). */
    fun forceClear(reason: SafeLine) {
        val held = holder.getAndSet(null) ?: return
        SetupLog.w(SetupTag.RECORDER_CONN, SafeLine.of(SetupLines.RC_DROPPING, Arg.line(reason)))
        lastDroppedBinder = held.asBinder()
        _connected.value = false
        runCatching { onDeath?.invoke() }.onFailure { SetupLog.w(SetupTag.RECORDER_CONN, SafeLine.of(SetupLines.RC_ON_DEATH_FAILED, Arg.failure(it))) }
    }

    /**
     * The binder most recently dropped, by a death or a clear (W3-G05 §16.1): the keep-alive's death hook reads it to tell the probe's own
     * retire from a real death. Only a marker for that comparison; nothing is done with it.
     */
    @Volatile
    var lastDroppedBinder: IBinder? = null
        private set

    /**
     * [forceClear] for ONE recorder (W3-G05 §14.6, §15.4 R2-M2): clears only if [expected] is still the held one, as a single
     * compare-and-set on the holder, so a probe result for a replaced recorder never drops its successor. The death hook runs only
     * on success. False, with a line, when the held recorder is another one or none.
     */
    fun clearIfCurrent(expected: IRecorderService, reason: SafeLine): Boolean {
        val held = holder.get()
        if (held == null || held.asBinder() !== expected.asBinder() || !holder.compareAndSet(held, null)) {
            SetupLog.i(SetupTag.RECORDER_CONN, SafeLine.of(SetupLines.RC_CLEAR_IF_CURRENT_REPLACED))
            return false
        }
        SetupLog.w(SetupTag.RECORDER_CONN, SafeLine.of(SetupLines.RC_DROPPING, Arg.line(reason)))
        lastDroppedBinder = held.asBinder()
        _connected.value = false
        runCatching { onDeath?.invoke() }.onFailure { SetupLog.w(SetupTag.RECORDER_CONN, SafeLine.of(SetupLines.RC_ON_DEATH_FAILED, Arg.failure(it))) }
        return true
    }

}
