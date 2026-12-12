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
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.system.diagnostics.HandoverLog
import com.baba.callvault.utils.DurablePrefs
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch

/** The stale recorder the app was handed after an install-over, kept ONLY on a positive proof (W5 G04-D2 §2.2). Never armed, never given recording commands. */
internal class StaleHostHandle(
    val binder: IBinder, val hostApk: String, val pid: Int, val startTicks: Long,
    /** The death link made for this binder, so a replaced handle can unlink it. */
    val onDeath: IBinder.DeathRecipient? = null,
)

/**
 * The persisted hand-over state (W5 G04-D2 §2.2, §2.4): the try counters for one stale daemon lifetime and the in-flight mark. Written with
 * commit() off the main thread (the runner's own thread); read at process start to tell an app death after the ask (`HO_HANDLE_LOST`).
 */
@DurablePrefs(offMain = "SideloadHandoverRunner runs on the process scope (IO); the process-start read runs on the app-start release thread")
internal object HandoverStore {
    private const val FILE = "cv_sideload_handover"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun loadTries(context: Context, stalePid: Int, startTicks: Long, boot: Int): SideloadHandoverPolicy.Tries {
        // A wrong-typed value (a corrupt or hand-edited file) reads as a fresh record: a throw here would fail every pass and kill the hand-over for good.
        val saved = runCatching {
            val p = prefs(context)
            SideloadHandoverPolicy.Tries(
                p.getInt("pid", -1), p.getLong("ticks", -1L), p.getInt("count", 0), p.getLong("last", 0L), p.getInt("boot", -1),
                p.getInt("spawns", 0), p.getLong("spawn_last", 0L),
            )
        }.getOrNull() ?: return SideloadHandoverPolicy.Tries.none(stalePid, startTicks, boot)
        return saved.forDaemon(stalePid, startTicks, boot)
    }

    fun saveTries(context: Context, t: SideloadHandoverPolicy.Tries) {
        prefs(context).edit().putInt("pid", t.stalePid).putLong("ticks", t.staleStartTicks).putInt("count", t.count)
            .putLong("last", t.lastFailElapsed).putInt("boot", t.bootCount)
            .putInt("spawns", t.spawns).putLong("spawn_last", t.lastSpawnElapsed).commit()
    }

    /** [procStart] is the writing process's start (elapsedRealtime): a mark written by THIS process is a live hand-over, not a lost one (r2 L4). */
    fun writeMark(context: Context, stage: SideloadHandoverRunner.Stage, stalePid: Int, boot: Int, procStart: Long = android.os.Process.getStartElapsedRealtime()) {
        prefs(context).edit().putString("stage", stage.name).putInt("mark_pid", stalePid).putInt("mark_boot", boot).putLong("mark_proc", procStart).commit()
    }

    /** The start of the process that wrote the mark, or -1 when unknown. */
    fun markProcess(context: Context): Long = runCatching { prefs(context).getLong("mark_proc", -1L) }.getOrDefault(-1L)

    /** The stage a previous process left behind (NONE when it ended cleanly). */
    fun leftStage(context: Context): SideloadHandoverRunner.Stage =
        runCatching { SideloadHandoverRunner.Stage.valueOf(prefs(context).getString("stage", null) ?: "NONE") }.getOrDefault(SideloadHandoverRunner.Stage.NONE)
}

/**
 * Keeps the stale handle and runs the hand-over on the process scope (the process scope). Every trigger only posts here: the
 * provider call, a ring and the keep-alive tick do no I/O on their own thread (W5 G04-D2 §2.3).
 */
internal object SideloadHandoverWiring {
    @Volatile private var handle: StaleHostHandle? = null
    @Volatile private var runner: SideloadHandoverRunner? = null
    /** One pass at a time: a trigger that finds one running does nothing (the runner re-reads everything at its own next pass). */
    private val running = AtomicBoolean(false)

    /** The kept stale recorder's binder, or null. For the arrival's second busy read. */
    fun staleBinder(): IBinder? = handle?.binder?.takeIf { runCatching { it.isBinderAlive }.getOrDefault(false) }

    /** True when a stale handle is kept (the ring and tick triggers post only then: one `execute` per ring). */
    fun hasHandle(): Boolean = handle != null

    /** [proven]: the G13 proof (an EQUAL install secret, or an absent one with a matching fallback record). Anything else is never kept (`HO_SKIP(UNPROVEN)`). */
    fun keep(context: Context, binder: IBinder, hostApk: String?, pid: Int, startTicks: Long, proven: Boolean, onKept: (Context) -> Unit = ::post): Boolean {
        if (!proven || hostApk.isNullOrEmpty() || pid <= 0) return false
        val previous = handle
        // The same binder delivered again keeps its one death link (r2 Kotlin L2): a second link per redelivery only grew the list.
        if (previous?.binder === binder) { onKept(context); return true }
        val recipient = IBinder.DeathRecipient { if (handle?.binder === binder) handle = null }
        runCatching { binder.linkToDeath(recipient, 0) }.onFailure { return false }
        // A replaced handle's link is removed (r2 L9).
        previous?.onDeath?.let { old -> runCatching { previous.binder.unlinkToDeath(old, 0) } }
        handle = StaleHostHandle(binder, hostApk, pid, startTicks, recipient)
        onKept(context)
        return true
    }

    /**
     * Process start (off the main thread): a mark ASKED or STARTED left by a previous process, with no handle (a new process has none), is told
     * as `HO_HANDLE_LOST`, then cleared so it is told once.
     */
    fun reportLeftMark(
        context: Context, ownProcStart: Long = android.os.Process.getStartElapsedRealtime(), log: (SideloadHandoverRunner.Event) -> Unit = { HandoverLog.record(context, it) },
    ) {
        val at = HandoverFacts.leftAt(HandoverStore.leftStage(context)) ?: return
        // A mark THIS process wrote (the kept delivery arrives at process start and may already have asked) is a live hand-over, not a lost one (r2 L4).
        if (HandoverStore.markProcess(context) == ownProcStart) return
        log(SideloadHandoverRunner.Event.HandleLost(at))
        HandoverStore.writeMark(context, SideloadHandoverRunner.Stage.NONE, -1, RecorderTrustStore.bootCount(context))
    }

    /** A fresh recorder binder is ready: [dump] reads one of its diagnostic dumps. A successor that stayed is told once (once per binder). */
    fun reportStayed(dump: (String) -> String?, log: (SideloadHandoverRunner.Event) -> Unit) {
        val answer = runCatching { dump(HandoverStay.DUMP_KEY) }.getOrNull()
        if (HandoverFacts.stayedOf(answer)) log(SideloadHandoverRunner.Event.Stayed)
    }

    /** A fresh recorder binder is ready: when it arrived by hand-over and a call is up, `HO_LATE_START`. Phase and age are read only for such a recorder. */
    fun reportLateStart(
        arrivedByHandover: Boolean, phase: () -> CallPhase.Phase, answeredAgeMs: () -> Long?, log: (SideloadHandoverRunner.Event) -> Unit,
    ) {
        if (!arrivedByHandover) return
        val p = runCatching(phase).getOrDefault(CallPhase.Phase.ANSWERED)
        HandoverFacts.lateStartOf(p, if (p == CallPhase.Phase.ANSWERED) runCatching(answeredAgeMs).getOrNull() else null)?.let(log)
    }

    /**
     * [reportLateStart] for a ready that runs later than the arrival (BabApps #562): the phase is read now, so a call that began after the recorder came is
     * not a late start. Told only when the ring or the answer is known to be at or before the arrival ([HandoverFacts.lateStartOfReplay]); an unreadable
     * phase or time is unknown and tells nothing.
     */
    fun reportLateStartOfReplay(
        arrivedByHandover: Boolean, phase: () -> CallPhase.Phase, answeredAgeMs: () -> Long?, ringedAtOrBefore: () -> Boolean,
        log: (SideloadHandoverRunner.Event) -> Unit,
    ) {
        if (!arrivedByHandover) return
        val p = runCatching(phase).getOrNull() ?: return
        val age = if (p == CallPhase.Phase.ANSWERED) runCatching(answeredAgeMs).getOrNull() else null
        val ringed = p == CallPhase.Phase.RINGING && runCatching(ringedAtOrBefore).getOrDefault(false)
        HandoverFacts.lateStartOfReplay(p, age, ringed)?.let(log)
    }

    /**
     * A fresh recorder binder is ready (`onDaemonReady`): the successor's stay and the late start are told. It runs once per delivery: on the delivery's
     * binder thread INSIDE the swap's write lock, or, when the recorder came before the application's onCreate, on a worker ([replayed]). Either way it does
     * only the cheap reads here and posts the rest: the bounded stay read (up to 500 ms) and the phase read run off that thread (r2 Kotlin M2, L6).
     * [offThread] is a seam; the default runs on the process scope.
     *
     * [arrivedByHandover] and [arrivedAt] belong to the delivery (its ready record), so a replay judges the recorder that came, not the call state of
     * a later moment: the flag is only set while the arrival is armed and is never read again afterwards.
     */
    fun onDaemonReady(
        context: Context, service: IRecorderService, offThread: ((() -> Unit) -> Unit)? = null,
        phaseOf: (Context) -> CallPhase.Phase = { CallPhaseReader.readLogged(it).phase }, logTo: ((SideloadHandoverRunner.Event) -> Unit)? = null,
        arrivedByHandover: Boolean = SideloadHandover.isArrivingByHandover(), arrivedAt: Long = SystemClock.elapsedRealtime(), replayed: Boolean = false,
        ringedAtOrBefore: (Long) -> Boolean = { com.baba.callvault.services.recording.VoipRingMemory.ringingAtOrBefore(it) },
    ) {
        val app = context.applicationContext
        installLog(app)
        val log: (SideloadHandoverRunner.Event) -> Unit = logTo ?: { HandoverLog.record(app, it) }
        // The late-start line is DECIDED here, at the arrival's own time (r2b Kotlin N1: a call that starts after the arrival must not be
        // told as a late start). The phase read is in-process; only the writing of the line is posted.
        var lateLine: SideloadHandoverRunner.Event? = null
        val answeredAge = { com.baba.callvault.services.recording.VoipRingMemory.answeredAgeMs(arrivedAt) }
        if (replayed) reportLateStartOfReplay(arrivedByHandover, { phaseOf(app) }, answeredAge, { ringedAtOrBefore(arrivedAt) }) { lateLine = it }
        else reportLateStart(arrivedByHandover, { phaseOf(app) }, answeredAge) { lateLine = it }
        val work = {
            reportStayed({ key ->
                StaleBinderCalls.runOrNull(SwapStartGate.BUSY_READ_CAP_MS) { Reply(service.diagnosticDump(key, null)) }?.text
            }, log)
            lateLine?.let(log)
            Unit
        }
        (offThread ?: ::postToProcessScope)(work)
    }

    private fun postToProcessScope(work: () -> Unit) {
        runCatching {
            com.baba.callvault.ProcessScope.scope.launch {
                try {
                    work()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Exception) {
                    com.baba.callvault.utils.AppLogger.w("CV:Handover", "hand-over ready step threw ${t.javaClass.simpleName}")
                }
            }
        }.onFailure { com.baba.callvault.utils.AppLogger.w("CV:Handover", "hand-over ready step not posted ${it.javaClass.simpleName}") }
    }

    /** The hand-over gave up or the stale recorder cannot do it, for the stale recorder pid below (§2.12). Cleared when the handle goes. */
    @Volatile private var toldPid = -1

    /**
     * §2.12: the Home notice "updated but couldn't restart its recorder without Wi-Fi". On while a stale handle is kept, the hand-over gave up or the
     * stale recorder cannot do one, and no recorder is held; a held recorder or a dead handle clears it. Two volatile reads and a ping.
     */
    fun needsWifiNotice(): Boolean = needsWifiNotice(handle?.pid, toldPid, RecorderConnection.isConnected)

    internal fun needsWifiNotice(handlePid: Int?, toldPid: Int, recorderHeld: Boolean): Boolean =
        handlePid != null && handlePid > 0 && handlePid == toldPid && !recorderHeld

    /** Marks the notice for the kept handle's pid: from a runner event only (a gave-up pass, or an answer of UNSUPPORTED). */
    internal fun noteTold(event: SideloadHandoverRunner.Event, pid: Int?) {
        val told = event is SideloadHandoverRunner.Event.GaveUp ||
            (event is SideloadHandoverRunner.Event.Answered && event.answer == SideloadHandoverRunner.Answer.Unsupported)
        if (told && pid != null && pid > 0) toldPid = pid
    }

    internal fun resetForTest() { toldPid = -1; handle = null }

    /** The keep-alive tick's decision (§2.3 trigger 3): a pass only while a stale handle is kept and no recorder is held. */
    fun tickShouldRun(hasHandle: Boolean, recorderHeld: Boolean): Boolean = hasHandle && !recorderHeld

    /**
     * Rides the keep-alive tick on the main looper: one volatile read, and at most one `launch` onto the process scope. It reads no binder of its own
     * ([recorderAlive] is the tick's own liveness reading, r2 L5), so nothing here is I/O.
     */
    fun onKeepAliveTick(context: Context, recorderAlive: Boolean) {
        if (!hasHandle()) return
        if (tickShouldRun(hasHandle = true, recorderHeld = recorderAlive)) post(context)
    }

    /** The stale calls' give-ups are said in the always-on log. */
    private fun installLog(app: Context) { StaleBinderCalls.log = { line -> HandoverLog.recordLine(app, line) } }

    fun post(context: Context) {
        val app = context.applicationContext
        installLog(app)
        if (handle == null) return
        if (!running.compareAndSet(false, true)) return
        // The process scope (IO): nothing runs on the caller's thread (a provider call, a ring, a tick). The pass is bounded (about 16 s) and holds no lock.
        runCatching {
            com.baba.callvault.ProcessScope.scope.launch {
                try {
                    runnerFor(app).runOnce()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Exception) {
                    // Never silent: a pass that threw is one line with its class, and the next trigger runs a fresh pass.
                    com.baba.callvault.utils.AppLogger.w("CV:Handover", "hand-over pass threw ${t.javaClass.simpleName}")
                } finally {
                    running.set(false)
                }
            }
        }.onFailure { running.set(false) }
    }

    private fun runnerFor(app: Context): SideloadHandoverRunner =
        runner ?: synchronized(this) { runner ?: SideloadHandoverRunner(RealDeps(app)).also { runner = it; SideloadHandover.install(it) } }

    private class Reply(val text: String?)

    private class RealDeps(private val app: Context) : SideloadHandoverRunner.Deps {
        private val boot get() = RecorderTrustStore.bootCount(app)

        override fun snapshot(): SideloadHandoverRunner.Snapshot {
            val prefs = AppPreferences(app)
            val h = handle
            return SideloadHandoverRunner.Snapshot(
                standaloneMode = BackendChoice.of(prefs.getPrivilegedMode()) == BackendChoice.ADB,
                recordingStopped = prefs.getRecordingState() == RecordingState.STOPPED,
                recorderHeld = RecorderConnection.service?.asBinder()?.let { runCatching { it.pingBinder() }.getOrDefault(false) } == true,
                handleAlive = h != null && runCatching { h.binder.isBinderAlive }.getOrDefault(false),
                installedApk = app.applicationInfo.sourceDir, handleApk = h?.hostApk, launcherLive = SideloadHandover.launcherLive,
                stalePid = h?.pid ?: -1, staleStartTicks = h?.startTicks ?: -1L,
            )
        }

        override fun loadTries(stalePid: Int, staleStartTicks: Long) = HandoverStore.loadTries(app, stalePid, staleStartTicks, boot)
        override fun saveTries(t: SideloadHandoverPolicy.Tries) = HandoverStore.saveTries(app, t)
        private var toldNoPermission = false
        @Volatile private var lastReading: CallPhase.Reading? = null
        override fun lastPhaseReading(): CallPhase.Reading? = lastReading

        override fun phase(): CallPhase.Phase {
            val r = CallPhaseReader.readLogged(app)
            lastReading = r
            // Once: a known-missing phone permission is read from the signals that need none (G04-D2 r3 M2), and the log says so.
            if (r.basis == CallPhase.Basis.NO_PHONE_PERMISSION_NONE && !toldNoPermission) {
                toldNoPermission = true
                log(SideloadHandoverRunner.Event.PhaseUnreadable)
            }
            return r.phase
        }

        override fun staleBusy(): Boolean? {
            val b = handle?.binder ?: return null
            val dump = StaleBinderCalls.runOrNull(SwapStartGate.BUSY_READ_CAP_MS) {
                Reply(runCatching { IRecorderService.Stub.asInterface(b).diagnosticDump(RecorderBusy.DUMP_KEY, null).orEmpty() }.getOrNull())
            }?.text
            return when (HandoverArrivalBusy.readOf(dump)) {
                HandoverArrivalBusy.Read.UNREAD -> null // no answer is busy, decided by the policy
                HandoverArrivalBusy.Read.FREE -> false
                else -> true
            }
        }

        override fun newNonce(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

        override fun ask(installedApk: String, nonce: String): SideloadHandoverRunner.Answer {
            val b = handle?.binder ?: return SideloadHandoverRunner.Answer.NoAnswer
            // A recorder below level 2 is never sent the transaction (HandoverAsk); the level read and the transaction have their own bounds.
            return HandoverAsk.ask(IRecorderService.Stub.asInterface(b), installedApk, nonce)
        }

        override fun successorArrived(): Boolean {
            val held = RecorderConnection.service?.asBinder() ?: return false
            return held !== handle?.binder && runCatching { held.isBinderAlive }.getOrDefault(false)
        }

        override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean): Boolean =
            HandoverPoll.waitUntil(timeoutMs, cancelled, isDone, SystemClock::elapsedRealtime, Thread::sleep)

        override fun nowElapsed() = SystemClock.elapsedRealtime()
        override fun arrivalRefusal(nonce: String): SuccessorArrival.RefuseWhy? = SideloadHandover.arrivalRefusalFor(nonce)
        override fun arrivalEnded(nonce: String): Boolean = SideloadHandover.arrivalEndedFor(nonce)
        override fun staleChild(): String? {
            val b = handle?.binder ?: return null
            return StaleBinderCalls.runOrNull(SwapStartGate.BUSY_READ_CAP_MS) {
                Reply(runCatching { IRecorderService.Stub.asInterface(b).diagnosticDump(RecorderServiceImpl.HANDOVER_CHILD_DUMP_KEY, null) }.getOrNull())
            }?.text
        }
        override fun writeMark(stage: SideloadHandoverRunner.Stage) = HandoverStore.writeMark(app, stage, handle?.pid ?: -1, boot)

        override fun log(event: SideloadHandoverRunner.Event) {
            noteTold(event, handle?.pid)
            HandoverLog.record(app, event)
        }
    }

}

/** The deadline poll of the hand-over's waits. An interrupt ends the wait and is handed back, never swallowed (r2 Kotlin L3). */
internal object HandoverPoll {
    private const val POLL_MS = 100L

    fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean, now: () -> Long, sleep: (Long) -> Unit): Boolean {
        val end = now() + timeoutMs
        do {
            if (isDone()) return true
            if (cancelled()) return false
            try {
                sleep(POLL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        } while (now() < end)
        return isDone()
    }
}
