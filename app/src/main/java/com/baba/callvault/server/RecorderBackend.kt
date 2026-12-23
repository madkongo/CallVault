/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.server

import com.baba.callvault.services.recording.VoipCaptureController
import com.baba.callvault.integrations.adb.SwitchLog
import android.content.Context
import android.os.SystemClock
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.services.recording.CallActivity
import com.baba.callvault.services.recording.DaemonKeepAliveService
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import com.baba.callvault.utils.safelog.templates.SetupLines
import com.baba.callvault.utils.safelog.templates.SwitchLines
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.utils.safelog.ListSep

/**
 * The one way to get a recorder running, whichever backend the user chose.
 *
 * Everything that needs the daemon — app start, a boot, an incoming call, the offline path, a
 * post-update relaunch — calls [ensureRunning] and does not care how it is served. The mode lives in
 * [AppPreferences.getPrivilegedMode]; the two implementations are [RecorderServerLauncher] (our own
 * ADB daemon) and [ShizukuBackend].
 *
 * Deliberately the same shape as `RecorderServerLauncher.ensureServerRunning`: blocking, returns
 * whether a usable binder is now in [RecorderConnection]. The call sites predate Shizuku and should not
 * have to be restructured to gain it.
 */
object RecorderBackend {

    /** How long to wait for Shizuku to hand back a binder. Its bind is asynchronous. */
    private const val SHIZUKU_BIND_TIMEOUT_MS = 10_000L

    private const val POLL_MS = 100L

    /** Bound on each of the host calls made after a bring-up: the `ps` dump and the clear (G06-A, M8). */
    private const val STALE_CLEAR_CAP_MS = 2_000L

    /** §2.6: a non-call joiner gives up on a run quiet this long (the keep-alive's LAUNCH_BUDGET_MS, unchanged). */
    const val NON_CALL_JOIN_QUIET_MS = 45_000L

    /** How many stale hosts in a row one bind will retire before giving up. */
    private const val MAX_STALE_RETIREMENTS = 2

    /**
     * How long to wait for a torn-down recorder's binder to actually die before starting the next one.
     * Generous: getting this wrong reports the wrong backend as ready, which is worse than a slow switch.
     */
    internal const val TEARDOWN_TIMEOUT_MS = 5_000L

    /**
     * How long a caller waits for another thread's retire-and-rebind before giving up. Longer than the
     * worst case of one holder: a teardown, a bind wait and [MAX_STALE_RETIREMENTS] more teardowns.
     */
    private const val SHIZUKU_LOCK_WAIT_MS = 40_000L

    /**
     * One retire-or-bind at a time in Shizuku mode.
     *
     * After an install-over, the update receiver, the app start and the keep-alive all found the old
     * recorder at once, and each retired it and bound a new one (OP9, 2026-11-02 and 2026-11-03). Shizuku
     * keeps one record per service: the second bind replaced the first ("unable to find token"), the
     * recorder that did start answered a binding the app had already dropped, and the app waited for a
     * binder that never came. Recording was down for about a minute, until the keep-alive's next tick.
     * Held, the second caller finds the first one's fresh recorder and reuses it. Reentrant, because a
     * stale check inside a bind retires through [retireShizukuService].
     */
    internal val shizukuLock = ReentrantLock()

    /** [SHIZUKU_LOCK_WAIT_MS]; a seam so a test can wait out the lock without 40 s of real time. */
    @Volatile internal var shizukuLockWaitMs = SHIZUKU_LOCK_WAIT_MS

    /** The bound on a host's `destroy()` inside the switch and the restore (W3-G05 §15.2). A timeout aborts the switch. */
    internal const val DESTROY_CAP_MS = 3_000L
    internal const val DESTROY_QUEUE_MS = 500L

    /** How the last Shizuku bring-up ended (W3-G05 §3.4), for the switch's cause and for G07-B. */
    @Volatile
    var lastShizukuBind: ShizukuBind? = null
        private set

    /**
     * How the Shizuku bring-up THIS thread last ran ended. A call reads its own spare verdict here ([recordingDaemonSpared]), so another
     * caller's bring-up (the keep-alive rewarm, Settings) that throws or gives up on the lock can never overwrite it between the call's
     * bring-up and its read: a lost spare would send the call to a local fallback or handoff, a second voice capture that drops the
     * user's own side. Written on the calling thread only; cleared when a bring-up starts or throws.
     */
    private val threadShizukuBind = ThreadLocal<ShizukuBind?>()

    /**
     * Waits for the Shizuku lock in slices of [POLL_MS], asking [stop] between slices, so a start for a call that is already over never
     * queues the next call's bring-up behind it. Returns null when it holds the lock, else how it gave up: the ms waited and whether the
     * call's STOP (not the timeout) ended the wait.
     */
    private fun acquireShizukuLock(stop: () -> Boolean): LockGiveUp? {
        val total = shizukuLockWaitMs
        var waited = 0L
        while (true) {
            val slice = minOf(POLL_MS, total - waited).coerceAtLeast(0L)
            if (shizukuLock.tryLock(slice, TimeUnit.MILLISECONDS)) return null
            waited += slice
            if (waited >= total) return LockGiveUp(waited, stoppedByCall = false)
            if (stop()) return LockGiveUp(waited, stoppedByCall = true)
        }
    }

    private data class LockGiveUp(val waitedMs: Long, val stoppedByCall: Boolean)

    private inline fun <T> underShizukuLock(
        what: SetupLines,
        otherwise: T,
        noinline stop: () -> Boolean = { false },
        otherwiseStopped: T = otherwise,
        block: () -> T,
    ): T {
        val gaveUp = acquireShizukuLock(stop)
        if (gaveUp != null) {
            if (gaveUp.stoppedByCall) {
                SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_LOCK_STOPPED_BY_CALL, Arg.line(SafeLine.of(what)), Arg.ms(gaveUp.waitedMs)))
                return otherwiseStopped
            }
            SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_LOCK_GAVE_UP, Arg.line(SafeLine.of(what)), Arg.ms(gaveUp.waitedMs)))
            return otherwise
        }
        try {
            return block()
        } finally {
            shizukuLock.unlock()
        }
    }

    /** The one standalone bring-up in progress, shared by every caller. See [SingleFlight]. */
    private val adbBringUp = SingleFlight<LaunchResult>()

    /** R2-M1: non-call callers waiting for the standalone run in flight (the keep-alive, Settings, boot). */
    private val nonCallJoiners = java.util.concurrent.atomic.AtomicInteger(0)

    /** G06-D r2 M1: how many CALL bring-ups ever joined a standalone run; a run that saw this grow had a call take part in it. */
    private val callJoins = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * R2-M1: the stop the run's leader works under. The leading call's STOP ends the run only when no non-call caller waits for
     * it; otherwise the call detaches (one line) and the run goes on, so the keep-alive never reads a call's STOP as a failure.
     */
    private fun leaderStop(context: Context, caller: BringUpCaller, callStop: () -> Boolean): () -> Boolean {
        val detachSaid = java.util.concurrent.atomic.AtomicBoolean(false)
        return {
            when {
                !callStop() -> false
                nonCallJoiners.get() > 0 -> {
                    if (detachSaid.compareAndSet(false, true)) {
                        timeline(context, SafeLine.of(SwitchLines.SW_BU_CALL_START_ENDED, Arg.code(caller), Arg.count(nonCallJoiners.get())))
                    }
                    false
                }
                else -> true
            }
        }
    }

    /** W3-G06 §2.3 row 3: a standalone bring-up is in flight (a volatile read; it can be stale, never a promise). */
    val standaloneRunInFlight: Boolean get() = adbBringUp.isRunning

    /** Standalone (our own ADB daemon) is the saved mode; unreadable counts as not standalone (no fast path, today's path). */
    fun isStandaloneMode(context: Context): Boolean =
        runCatching { BackendChoice.of(AppPreferences(context).getPrivilegedMode()) == BackendChoice.ADB }.getOrDefault(false)

    /** This app-side class's one door to the always-on transport timeline (it runs in the app process, never in the daemon). */
    private fun timeline(context: Context, line: SafeLine) = TransportTimeline.event(context, line)

    /**
     * The last standalone run that COMPLETED (G06-A, review M5), or null in Shizuku mode. Written only by the run's own
     * leader, as its last step, so a run still in flight never changes what a caller of [recordingDaemonSpared] reads.
     */
    @Volatile private var lastCompletedRun: LaunchResult? = null
    private val ledRunThisCall = ThreadLocal<Boolean>() // BabApps #538: a caller that only joined shares the leader's one result and counts no failed run

    /**
     * Asks the host to clear other recorder processes. Before it does, the always-on timeline gets the shell-user process
     * list with parents and start times, so a report shows what was there and who started it (BabApps #95). The dump is
     * one `ps` through the host, taken only here, once per bring-up.
     *
     * Both calls are bounded (G06-A, #214, r1 M8): a host that does not answer within [STALE_CLEAR_CAP_MS] cannot hold the
     * call's start. A call that did not answer is said as unknown, never as "nothing to clear".
     */
    private fun clearStaleRecorders(context: Context, caller: BringUpCaller, withProcessList: Boolean) {
        val service = RecorderConnection.service ?: return
        // Only after a real launch: an ensureRunning that found the recorder up must not add a `ps` to a call's start.
        val psLine = if (!withProcessList) null else {
            val ps = BoundedCall.run(BoundedName.STALE_PS, STALE_CLEAR_CAP_MS, log = { SetupLog.w(SetupTag.RECORDER_BACKEND, it) }) {
                service.diagnosticDump("processes_times", null)
            }
            StaleClearLine.unansweredLine(ps)?.let { SafeLine.of(SwitchLines.SW_BU_PS_NO_ANSWER, Arg.line(it)) }
                ?: SafeLine.of(SwitchLines.SW_BU_PS_BEFORE, Arg.line(BringUpProcessLines.of((ps as BoundedResult.Done).value)))
        }
        val said = listOfNotNull(psLine, clearLeftovers(service))
        if (said.isNotEmpty()) {
            val line: SafeLine = SafeLine.of(SwitchLines.SW_BU_BY, Arg.code(caller), Arg.list(said.map { Arg.line(it) }, ListSep.SEMICOLON))
            runCatching { timeline(context, line) }
        }
    }

    /**
     * The bounded "clear other recorder processes" call to [service], then the host's own count of what it did (the
     * [StaleRecorderScan.DUMP_KEY] dump). Returns the line to say, or null when there was nothing to clear.
     */
    private fun clearLeftovers(service: IRecorderService): SafeLine? {
        val r = BoundedCall.run(BoundedName.STALE_KILL, STALE_CLEAR_CAP_MS, log = { SetupLog.w(SetupTag.RECORDER_BACKEND, it) }) {
            service.killStaleRecorders()
            service.diagnosticDump(StaleRecorderScan.DUMP_KEY, null).orEmpty()
        }
        return StaleClearLine.unansweredLine(r)?.let { SafeLine.of(SwitchLines.SW_BU_CLEAR_NO_ANSWER, Arg.line(it)) }
            ?: StaleClearLine.describeLine((r as BoundedResult.Done).value).also {
                // W3-G06 §2.3 (e): only a FINISHED clear marks this host for the call-start fast path.
                StaleClearMemo.noteCleared(runCatching { service.asBinder() }.getOrNull())
            }
    }

    /**
     * Makes sure a recorder is running and its binder is in [RecorderConnection].
     *
     * @return true when a binder is available, false when it could not be obtained — a normal outcome
     *   for Shizuku mode on a phone where Shizuku is not running, and never an exception.
     */
    /**
     * True when the last COMPLETED standalone bring-up left a daemon that is recording the call alone: nothing else may
     * record that call. Only meaningful in standalone mode, so a Shizuku user never gets this abort. Read from that run's
     * own [LaunchContext] (G06-A), never from a value a run still in flight could reset. G06-B replaces it with the
     * call's own verdict.
     */
    fun recordingDaemonSpared(context: Context): Boolean {
        val choice = runCatching { BackendChoice.of(AppPreferences(context).getPrivilegedMode()) }.getOrNull()
        return when (choice) {
            BackendChoice.ADB -> lastCompletedRun?.context?.sparedDaemon == true
            // W3-G05 §15.4 (R2-M3): the Shizuku branch reads the last COMPLETED Shizuku bring-up's own result, never one in flight.
            BackendChoice.SHIZUKU -> threadShizukuBind.get() == ShizukuBind.SparedRecordingHost
            null -> false
        }
    }

    /**
     * @param shizukuBindWaitMs how long a Shizuku bring-up polls for the binder. The switch passes the binding's own answer window
     *   ([ShizukuBinding.ANSWER_TIMEOUT_MS], W3-G05 §14.2), so a host that answers at 12 s counts as up; every other caller keeps 10 s.
     */
    fun ensureRunning(context: Context, timeoutMs: Long = 24_000, shizukuBindWaitMs: Long = SHIZUKU_BIND_TIMEOUT_MS): Boolean {
        threadShizukuBind.set(null) // this thread's earlier verdict never stands for a new bring-up
        val prefs = AppPreferences(context)
        // The delivery rule reads the saved mode at each arrival (W3-G05 §15.1); every bind comes after this call.
        ShizukuBackend.attach(context)
        // STOPPED is the user's master switch off: no proactive path — app start, boot, the startup
        // warmup — may bring the recorder up. Observed on the OP9 (2026-10-11): after a Stop, the next
        // app launch cold-started the daemon here and even armed VoIP, undoing the teardown. A
        // Turning recording back on flips the pref to ACTIVE before RecordingSwitch.bringUp() reaches this, so
        // this never blocks the user turning recording back on.
        if (prefs.getRecordingState() == RecordingState.STOPPED) {
            SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_RECORDING_STOPPED))
            return false
        }
        val mode = prefs.getPrivilegedMode().also { ledRunThisCall.set(false) }
        return when (BackendChoice.of(mode)) {
            BackendChoice.ADB -> {
                val caller = callerOf()
                // A sideload hand-over in flight steps aside for an ANSWERED call, never for a ring (W5 G04-D2 §2.6).
                if (BringUpDeadline.isSet()) SideloadHandover.onCallBringUp { CallPhaseReader.readLogged(context).phase }
                // A background pairing probe (review C130) must not delay a call: cancel it and wait, bounded by its own short budget.
                if (!com.baba.callvault.services.recording.PairingProbeGate.shared.cancelAndAwait(com.baba.callvault.services.recording.PairingProbe.MAX_RUN_MS + 1_000L)) {
                    SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_PROBE_NOT_FINISHED))
                }
                // ONE bring-up at a time for every caller (BabApps #95): the launch and the clearing of leftovers that
                // follows it. A caller that arrives meanwhile waits for that run and shares its result, instead of
                // running its own "clear other recorder processes" against the host the first one just started.
                // A call's start joins stop-aware (W3-G06 §2.5): its STOP ends the wait at the next slice; other callers wait as before.
                // A non-call joiner gives up when the run crossed no step boundary for 45 s (§2.6, NH4): a wedge, never a slow launch.
                val isCall = BringUpDeadline.isSet()
                val first = sharedStandaloneRun(context, caller, timeoutMs, isCall)
                // R3-L2: a non-call caller that joined just after the leading call read its STOP (no joiner yet) got a result the
                // call's STOP made, not its own. It runs once more for itself; it never reads a call's STOP as a failure.
                if (isCall && !first.connected && first.context.stoppedByRefresh && !first.context.isCall) {
                    // M1 (BabApps #496, round 2): the run this call joined was led by the pairing refresh's relaunch, which ended because this very call
                    // arrived. That is not this call's answer: it brings the recorder up for itself.
                    timeline(context, SafeLine.of(SwitchLines.SW_BU_JOINED_REFRESH_STOPPED, Arg.code(caller)))
                    sharedStandaloneRun(context, caller, timeoutMs, isCall = true).connected
                } else if (!isCall && !first.connected && first.context.stoppedByCall) {
                    timeline(context, SafeLine.of(SwitchLines.SW_BU_JOINED_STOPPED, Arg.code(caller)))
                    sharedStandaloneRun(context, caller, timeoutMs, isCall = false).connected
                } else {
                    first.connected
                }
            }
            BackendChoice.SHIZUKU -> {
                lastCompletedRun = null
                ensureShizukuRunning(context, shizukuBindWaitMs, isCall = BringUpDeadline.isSet(), caller = callerOf()) == ShizukuBind.ReadyBound
            }
        }.also { up -> runCatching { com.baba.callvault.services.boot.StartupNotices.onRunEnded(context, up, BringUpDeadline.isSet(), ledRunThisCall.get() == true || BackendChoice.of(mode) == BackendChoice.SHIZUKU) } } // BabApps #538: one counted run per led run
    }

    /** Test seam: the caller the stack would name. Null in production. */
    @Volatile internal var callerOverride: BringUpCaller? = null

    private fun callerOf(): BringUpCaller = callerOverride ?: RecorderCaller.of(Throwable().stackTrace)

    /** One shared standalone run (SingleFlight): this caller leads it or joins it. Its whole result, the run's own context included. */
    private fun sharedStandaloneRun(context: Context, caller: BringUpCaller, timeoutMs: Long, isCall: Boolean): LaunchResult {
        val callStop = BringUpDeadline.current()
        // Sampled BEFORE the run is entered: any call that joins a run this thread then leads joins after this read (G06-D r2 M1).
        val callJoinsAtStart = callJoins.get()
        val joinedAt = LaunchProgress.clock()
        var countedAsWaiting = false
        var ledThisRun = false
        try {
            val result = adbBringUp.run(
                onJoin = {
                    if (isCall) callJoins.incrementAndGet()
                    if (!isCall) {
                        nonCallJoiners.incrementAndGet()
                        countedAsWaiting = true
                    }
                    timeline(context, SafeLine.of(SwitchLines.SW_BU_JOINED, Arg.code(caller)))
                },
                joinStop = if (isCall) callStop else ({ LaunchProgress.wedged(joinedAt, NON_CALL_JOIN_QUIET_MS) }),
                onJoinStopped = {
                    timeline(
                        context,
                        if (isCall) SafeLine.of(SwitchLines.SW_BU_STOPPED_WAITING, Arg.code(caller))
                        else SafeLine.of(SwitchLines.SW_BU_GAVE_UP, Arg.code(caller), Arg.seconds(NON_CALL_JOIN_QUIET_MS / 1000), Arg.line(LaunchProgress.lastStepLine)),
                    )
                    LaunchResult(false, LaunchContext(caller, isCall))
                },
            ) {
                ledThisRun = true; ledRunThisCall.set(true)
                // This run's own context (G06-A): the launcher writes only here, so no other run can read or reset it.
                // It carries the CALLER's own call fact (G06-D): read on the caller's thread, never from the leader's stop.
                val launch = LaunchContext(caller, isCall)
                // G06-B2 r3 (R2-M1): a call's STOP detaches only that call. While a non-call caller (the keep-alive) waits for
                // this run, the leader's STOP does not end it; the run serves them on its own merits.
                BringUpDeadline.withStop(leaderStop(context, caller, callStop)) {
                    standaloneRun(context, launch, timeoutMs)
                }.also { lastCompletedRun = it }
            }
            // G06-D (#277): the diagnosis of a run that sent no binder happens HERE, after the single-flight slot was freed and the result
            // published: a call that joined this run has its answer already and never waits for a self-check or a ring read. Only the leader.
            // A call that joined this run, or that is up now, keeps the self-check away (G06-D r2 M1): asked again at the moment it would start.
            if (ledThisRun) selfCheckAfterNoBinder(context, result) { callJoins.get() != callJoinsAtStart || adbBringUp.isRunning || callActive(context) }
            return result
        } finally {
            if (countedAsWaiting) nonCallJoiners.decrementAndGet()
        }
    }

    /**
     * G06-D (#277): a launch that sent no binder is told WHY by a self-check of this build, once per process and APK path. Never on a call's
     * bring-up (it is a diagnosis, not a start), never while the launcher holds the heavy ADB lock (it has returned), never when the call's STOP
     * ended the run. A recorder that did come up has its earlier start-up failure read instead, on its own thread.
     */
    private fun selfCheckAfterNoBinder(context: Context, result: LaunchResult, callWantsRecorder: () -> Boolean) {
        val launch = result.context
        // A call's bring-up is a start, not a diagnosis: no ring read (up to 1 s) and no self-check (up to 3 s) on it.
        if (launch.isCall) return
        // The user moved to another mode while the run was going: this run served the mode they left.
        val stillStandalone = runCatching { BackendChoice.of(AppPreferences(context).getPrivilegedMode()) == BackendChoice.ADB }.getOrDefault(false)
        if (!stillStandalone) return
        if (result.connected) {
            // Cheap insurance on a SUCCESSFUL bring-up's return path: a throw here must never turn it into an exception for the caller (L2).
            // L4: never inline on a time-critical leader (the keep-alive's VoIP arming, the mode switch): deferred, told once.
            runCatching { RecorderStartupTrace.readOrDefer(context, RecorderConnection.service, launch.caller) { timeline(context, it) } }
                .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_START_TRACE_THREW, Arg.cls(it))) }
            return
        }
        if (!launch.launchedThisRun || launch.stoppedByCall || launch.sparedDaemon) return
        val apk = context.applicationInfo.sourceDir
        if (!LaunchSelfCheck.isDue(apk)) return
        runCatching { LaunchSelfCheck.run(context, apk, { !callWantsRecorder() }) { timeline(context, it) } }
            // Always on (L1): the setup journal ends at the first binder, so a throw told only there would never be seen.
            .onFailure { runCatching { timeline(context, SafeLine.of(RecorderLines.SC_THREW, Arg.cls(it))) } }
    }

    /** Any call signal (ring, handoff, VoIP included); an unreadable one counts as "a call" so the diagnosis stays away. */
    private fun callActive(context: Context): Boolean =
        runCatching { com.baba.callvault.services.recording.CallActivity.isActive(context) }.getOrDefault(true)

    /** One standalone run, led by this thread: the launch, then the clearing of leftovers. */
    private fun standaloneRun(context: Context, launch: LaunchContext, timeoutMs: Long): LaunchResult {
        val caller = launch.caller
        // G06-B debug faults (compiled out of release by DebugFaults): a slow leader (E2) and a run that never gets a binder (E3).
        val faults = DebugFaults.current()
        if (faults.has(DebugFaults.Fault.BRINGUP_SLOW_LEADER)) runCatching { Thread.sleep(faults.ms(DebugFaults.Fault.BRINGUP_SLOW_LEADER)) }
        if (faults.has(DebugFaults.Fault.BRINGUP_NO_BINDER)) {
            timeline(context, SafeLine.of(SwitchLines.SW_BU_DEBUG_FAULT, Arg.code(caller)))
            return LaunchResult(false, launch)
        }
        val launched = RecorderServerLauncher.ensureServerRunning(context, launch, timeoutMs)
        // The launch can take many seconds. If the user moved to Shizuku meanwhile, this bring-up served the
        // mode they left: its cleanup below would kill the Shizuku recorder (C107).
        val stillStandalone = runCatching {
            BackendChoice.of(AppPreferences(context).getPrivilegedMode()) == BackendChoice.ADB
        }.getOrDefault(true)
        if (!stillStandalone) {
            launch.sparedDaemon = false
            SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_MODE_CHANGED_MID_LAUNCH))
            timeline(context, SafeLine.of(SwitchLines.SW_BU_MODE_CHANGED, Arg.code(caller)))
            return LaunchResult(false, launch)
        }
        // Symmetric with the Shizuku branch: our daemon clears any Shizuku-hosted recorder left
        // over from a previous mode. Shizuku's own removal cannot reach a service started by an
        // older app version (its args no longer match), so this is the only thing that can.
        // G06-D (#366, W3-G06 §5.1): inside a death streak the `ps` dump is taken once, at the first relaunch; outside one, as before.
        if (launched) {
            val streak = com.baba.callvault.services.recording.DeathStreakLine.shared
            val now = SystemClock.elapsedRealtime()
            val dump = launch.launchedThisRun && streak.psDumpDue(now)
            clearStaleRecorders(context, caller, withProcessList = dump)
            if (dump) streak.noteDumpTaken(now)
        }
        return LaunchResult(launched, launch)
    }

    /**
     * Retires the Shizuku-hosted recorder and does not return until this process holds no recorder.
     *
     * The service is asked to exit ITSELF first. `stop(remove = true)` only asks *Shizuku* to destroy
     * it, and measured on the OP9 it does not: the process was still alive 30s later, so its binder
     * never died, [RecorderConnection.onBinderDied] rightly kept a binder that was still alive, and the
     * next `ensureRunning` "reused" the very recorder that had just been retired. We hold that binder
     * and destroy() exits the process, so this is the one teardown that does not depend on another app
     * acting on our behalf.
     *
     * Two callers, one failure each before they shared this:
     *  - leaving Shizuku mode, where the survivor left a STANDALONE app recording through scrcpy;
     *  - an install-over in Shizuku mode (2026-09-20), where the survivor was the pre-update process,
     *    holding a path to an APK that no longer existed. It answered `killStaleRecorders` by killing
     *    the fresh process Shizuku had just started, and the next call recorded nothing.
     *
     * A binder still held when [timeoutMs] runs out is dropped on purpose rather than carried forward:
     * whichever recorder comes up next clears the survivor, because `killStaleRecorders` runs on every
     * start — but only if the app is no longer attached to the survivor when it asks.
     *
     * @param host the recorder to retire. Named by the caller, not re-read here: nothing serialises a
     *   caller against a bind callback, and a fresh binder that lands between a caller's diagnosis and
     *   this call must not be the one destroyed while the diagnosed one lives on.
     * The mode switch does not come here: it tears down through [tearDownForSwitch], whose recording check is the switch gate read
     * after the lock wait (W3-G05 §14.1, H3), so no caller retires a recording host any more.
     *
     * @return false when the service was left alone because it is recording.
     */
    fun retireShizukuService(
        reason: SafeLine,
        timeoutMs: Long = TEARDOWN_TIMEOUT_MS,
        host: IRecorderService? = RecorderConnection.service,
    ): Boolean =
        underShizukuLock(SetupLines.RB_LOCK_RETIRE, otherwise = false) {
            retireShizukuServiceLocked(reason, timeoutMs, host)
        }

    /**
     * Retires the Shizuku recorder the health probe found not answering (W3-G05 §15.3, G05-D). Everything is decided again under
     * [shizukuLock], after any wait for it, right before the act:
     *  - [probed] must still be the held recorder, or it was replaced and is left alone;
     *  - the mode must still be Shizuku;
     *  - no call may be up ([CallActivity.isActive]; unreadable counts as up);
     *  - a bounded `isRecording()` that ANSWERS is a host that works: true means recording, false means it answers again; neither retires.
     *    Only a throw or a timeout goes on;
     *  - [beforeDestroy] then saves the retire count (false: nothing is destroyed), and only after that the bounded `destroy()`.
     * The teardown clears only [probed] ([RecorderConnection.clearIfCurrent]), never a successor. Not on main: it waits for a lock.
     */
    internal fun retireProbedHost(
        context: Context,
        probed: IRecorderService,
        teardownMs: Long = TEARDOWN_TIMEOUT_MS,
        beforeDestroy: () -> Boolean,
    ): ProbeRetire =
        underShizukuLock(SetupLines.RB_LOCK_RETIRE_PROBED, otherwise = ProbeRetire.LOCK_BUSY) {
            retireProbedHostLocked(context, probed, teardownMs, beforeDestroy)
        }

    private fun retireProbedHostLocked(
        context: Context,
        probed: IRecorderService,
        teardownMs: Long,
        beforeDestroy: () -> Boolean,
    ): ProbeRetire {
        if (RecorderConnection.service?.asBinder() !== probed.asBinder()) return ProbeRetire.REPLACED
        val mode = runCatching { AppPreferences(context).getPrivilegedMode() }.getOrNull()
        if (mode == null || !mode.needsShizuku) return ProbeRetire.MODE_CHANGED
        if (runCatching { CallActivity.isActive(context) }.getOrDefault(true)) return ProbeRetire.CALL_UP
        val answered = when (val r = BoundedCall.run(BoundedName.PROBE_ISREC, ModeSwitchGate.IS_RECORDING_CAP_MS) { probed.isRecording }) {
            is BoundedResult.Done -> r.value
            else -> null
        }
        if (answered == true) return ProbeRetire.RECORDING_AT_LOCK
        if (answered == false) return ProbeRetire.ANSWERED_AT_LOCK
        if (!beforeDestroy()) return ProbeRetire.REFUSED
        // A destroy that does not answer is still followed by the stop below: the host is not answering anything.
        destroyBounded(probed)
        runCatching { ShizukuBackend.stop(remove = true) }
            .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_STOP_SHIZUKU_FAILED, Arg.failure(it))) }
        awaitTeardown(DropReasons.hostDoesNotAnswer(), teardownMs, only = probed)
        return ProbeRetire.RETIRED
    }

    private fun retireShizukuServiceLocked(
        reason: SafeLine,
        timeoutMs: Long,
        host: IRecorderService?,
    ): Boolean {
        // Waited for the lock, and someone else already replaced this host: it is gone, and the binder
        // now held is the fresh one, which must not be torn down in its place.
        val current = RecorderConnection.service
        if (host != null && current?.asBinder() !== host.asBinder() &&
            !runCatching { host.asBinder().isBinderAlive }.getOrDefault(false)
        ) {
            SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_RETIRE_ALREADY_GONE))
            return true
        }
        // destroy() stops the recording and exits the process, and a daemon(true) service survives an
        // install — so it may be mid-call when the post-update recovery gets here. A stale host is a
        // problem for the NEXT call; ending this one to fix it trades a possible loss for a certain one.
        // An unanswered isRecording() counts as idle: a host that cannot answer is not one to protect.
        val isRecording = runCatching { host?.isRecording == true }.getOrDefault(false)
        if (isRecording) {
            SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_RETIRE_RECORDING))
            return false
        }
        // Past the recording check, right before the destroy: the death that follows is ours, not the phone's (BabApps #519).
        ShizukuRecorderHealth.onRecorderRetiredByUs(host?.asBinder(), SystemClock.elapsedRealtime())
        runCatching { host?.destroy() }
            .onFailure { SetupLog.d(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_DESTROY_NO_ANSWER, Arg.failure(it))) }
        runCatching { ShizukuBackend.stop(remove = true) }
            .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_STOP_SHIZUKU_FAILED, Arg.failure(it))) }
        awaitTeardown(reason, timeoutMs)
        return true
    }

    /**
     * Retires the recorder this process holds when it is not running from the APK installed now.
     *
     * The answer to "is this the right recorder?" that does not depend on the ORDER things happened in.
     * Two fixes before it each closed one order of events after an install-over — a late answer to a
     * stopped bind, and a stop that does not detach a live binder — and a third order got past both,
     * measured on the OP9 on 2026-09-20 at 13:00: Shizuku delivers a binder by service NAME, not by
     * connection, so the pre-update process's binder arrived on the new binding 5 ms after the fresh
     * process was started, was accepted as current, and was then told to clear "the others". It killed
     * the fresh process. The next call would have recorded nothing.
     *
     * A host that cannot answer — every build up to 2.4.0 — predates the question and so predates the
     * installed APK. A failed call is therefore read as stale, not as unknown.
     *
     * @return true when a stale host was retired and a new one must be bound; false when the host is
     *   current, when there is none, or when it is stale but recording a call (see
     *   [retireShizukuService] — a stale host is the next call's problem, never this one's).
     */
    fun retireIfStale(installedApkPath: String, timeoutMs: Long = TEARDOWN_TIMEOUT_MS): Boolean =
        underShizukuLock(SetupLines.RB_LOCK_CHECK_APK, otherwise = false) {
            retireIfStaleLocked(installedApkPath, timeoutMs)
        }

    private fun retireIfStaleLocked(installedApkPath: String, timeoutMs: Long): Boolean {
        val service = RecorderConnection.service ?: return false
        // A host that is already dead cannot answer, and must not be mistaken for one too old to: it
        // needs dropping, not retiring, and must not spend the caller's retry budget.
        if (!runCatching { service.asBinder().isBinderAlive }.getOrDefault(false)) {
            RecorderConnection.onBinderDied()
            return false
        }
        val hostApkPath = runCatching { service.hostApkPath() }.getOrNull()
        if (hostApkPath == installedApkPath) return false

        SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_RUNNING_FROM, ApkKindWord.orTooOld(hostApkPath, installedApkPath)))
        return retireShizukuService(DropReasons.apkReplaced(), timeoutMs, host = service)
    }

    /**
     * Waits for a torn-down recorder to actually be GONE before anyone asks whether one is running.
     *
     * destroy()/unbind only *ask*; the binder's death arrives asynchronously. Measured on the OP9:
     * the mode switch asked the ADB daemon to die at 16:11:56.731, and 3ms later ensureRunning saw
     * RecorderConnection still connected, reported "already connected; reusing existing binder",
     * and declared the switch ready — about the very daemon it had just killed. Shizuku was never
     * bound. The death landed 17ms after that, far too late to matter.
     */
    private fun awaitTeardown(reason: SafeLine, timeoutMs: Long = TEARDOWN_TIMEOUT_MS, only: IRecorderService? = null) {
        // [only]: a caller that retired one recorder waits for THAT one to go (a successor delivered meanwhile is not its concern).
        val stillHeld = { if (only == null) RecorderConnection.isConnected else RecorderConnection.service?.asBinder() === only.asBinder() }
        val clearedBy = SystemClock.elapsedRealtime() + timeoutMs
        while (stillHeld() && SystemClock.elapsedRealtime() < clearedBy) {
            Thread.sleep(POLL_MS)
        }
        if (!stillHeld()) {
            SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_PREVIOUS_GONE))
            return
        }
        // Do NOT carry this binder forward. It belongs to the host we just tore down, and keeping it
        // is how the app ended up in standalone mode recording through a Shizuku service — reported as
        // "Ready — using CallVault", with handoff, VoIP arming and speaker attribution all silently
        // absent. Dropping it makes the next ensureRunning start the right backend, or fail honestly.
        SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_PREVIOUS_STILL_CONNECTED, Arg.ms(timeoutMs)))
        if (only == null) RecorderConnection.forceClear(reason) else RecorderConnection.clearIfCurrent(only, reason)
    }

    /**
     * Mirrors the user's logging preference into the recorder host.
     *
     * The host is another process running as shell: it cannot read the app's preferences, so it cannot
     * decide this for itself and collects nothing until told. Called on every fresh binder — a daemon
     * that relaunched mid-session starts from scratch and would otherwise stay silent — and whenever
     * the user toggles logging.
     *
     * Never throws: an older host predating the method, or one that just died, must not take an app
     * path down with it.
     */
    fun syncDiagnostics(context: Context, service: IRecorderService? = RecorderConnection.service) {
        val wanted = runCatching { AppPreferences(context).isLoggingEnabled() }.getOrDefault(false)
        runCatching { service?.setDiagnosticsEnabled(wanted) }
            .onFailure { SetupLog.d(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_DIAG_SET_FAILED, Arg.failure(it))) }
    }

    /**
     * Throws away whatever the recorder host has collected.
     *
     * For the user deleting their log: "delete" has to mean the host's copy too, or lines the user
     * believed they had erased would surface in the next report. Draining and discarding does it
     * without a second AIDL method, since draining already empties the ring.
     */
    fun clearHostDiagnostics() {
        // Draining is batched (C138), so one call empties only the oldest slice: ask until nothing is left.
        runCatching { AppLogger.drainAll({ RecorderConnection.service?.drainDiagnostics() ?: emptyArray() }) }
            .onFailure { SetupLog.d(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_DIAG_CLEAR_FAILED, Arg.failure(it))) }
    }

    /**
     * Performs a whole mode switch and reports it — **the one definition of "the switch is finished".**
     *
     * A live binder is not the finish line. A switch tears things down, and the switch is not done until
     * everything it tore down is standing again; anything left running on its own thread afterwards is a
     * window in which the UI says "ready" and the app cannot do its job. That is not theoretical: VoIP
     * arming is a blocking IPC done on a separate thread, and a VoIP call landing before it completes is
     * **lost for good** — routing is fixed when the capture track is created, so there is no arming late
     * and no retry.
     *
     * In order, and synchronously:
     *  1. [switchTo] — tear the old backend down (or abort, W3-G05 §14.1), reconcile the settings, set the mode.
     *  2. [ensureRunning] — bring the new backend up and wait for its binder, within the target's own answer window (§14.2).
     *  3. **Restart the keep-alive**, as the switch's own start (§14.5). It is stopped before the teardown, and
     *     it *hosts VoIP detection*, so leaving it down silently costs detection as well as the daemon watchdog.
     *  4. **Wait for VoIP arming**, when the user has VoIP recording on, bounded at 5 s (§15.2).
     *
     * Only [ModeSwitchRunner]'s transaction calls this, holding the switch lock; the restore after a failure is the runner's.
     */
    internal fun completeSwitch(context: Context, to: PrivilegedMode, id: Long, trigger: String): SwitchRun {
        check(ModeSwitchRunner.holdsLock()) { "completeSwitch runs only inside ModeSwitchRunner's transaction" }
        val teardown = switchTo(context, to, id, trigger)
        if (teardown is Teardown.Aborted) {
            // Nothing was written: deliveries go back to the old mode at once (r2, L4), and the old mode's keep-alive comes back as
            // the switch's own start (§14.1).
            ModeSwitchRunner.stopJudgingDeliveries()
            runCatching { DaemonKeepAliveService.start(context, fromSwitch = true) }
                .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_KEEP_ALIVE_ABORTED_FAILED, Arg.failure(it))) }
            return SwitchRun(teardown)
        }
        ModeSwitchRunner.enterPhase(context, id, SwitchPhase.BRING_UP, to, SwitchBringUp.boundFor(to))
        com.baba.callvault.server.DebugFaults.current().ms(com.baba.callvault.server.DebugFaults.Fault.SWITCH_SLOW_TEARDOWN)
            .takeIf { it > 0 }?.let { Thread.sleep(it) }
        val up = SwitchBringUp.bringUp(context, to, endEarlyOnCall = true)

        runCatching { DaemonKeepAliveService.start(context, fromSwitch = true) }
            .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_KEEP_ALIVE_AFTER_SWITCH_FAILED, Arg.failure(it))) }

        // Shizuku mode's Wi-Fi join watch belongs to that mode only (review N15).
        runCatching { com.baba.callvault.services.recording.WifiJoinWatch.sync(context) }
            .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_WIFI_WATCH_FAILED, Arg.failure(it))) }

        ModeSwitchRunner.enterPhase(context, id, SwitchPhase.VOIP, to, ModeSwitchRunner.VOIP_BOUND_MS)
        val voip = SwitchBringUp.armVoip(context, up.connected)
        SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_SWITCH_COMPLETE, Arg.code(to), Arg.flag(up.connected), Arg.flag(voip.armed), Arg.flag(voip.timedOut)))
        // A recorder is up in the new mode, so a "cannot record" warning from the old one is now false — and
        // nothing else would clear it. Seen on the OP9: Shizuku died in Shizuku mode (warning correct), the
        // switch to standalone succeeded, and the Shizuku warning stayed up over a working recorder.
        if (up.connected && !voip.timedOut) {
            runCatching { com.baba.callvault.services.boot.StartupNotices.onRecorderReady(context, com.baba.callvault.services.boot.StartupNotices.ReadySource.MODE_SWITCH) }
        }
        val cause = when {
            voip.timedOut -> SwitchCause(VOIP_NO_ANSWER, com.baba.callvault.R.string.mode_switch_cause_voip_no_answer)
            else -> up.cause
        }
        return SwitchRun(teardown, up.connected, voip.armed, voip.timedOut, cause)
    }

    /** The cause code of a VoIP arm that did not answer within its bound (§15.2); the dialog words that restore apart (R3-L1). */
    const val VOIP_NO_ANSWER = "VOIP_NO_ANSWER"

    /**
     * Moves to [to], stopping whatever the old mode had running first, or aborts without writing anything (W3-G05 §14.1).
     *
     * The order is the point. Two shell-uid recorders would compete for the same audio input and the
     * loser is not predictable, so the old one is stopped and only then is the new one started.
     *
     * Holding the switch lock only ([ModeSwitchRunner]); tests take it through [ModeSwitchRunner.underSwitchLock].
     */
    internal fun switchTo(
        context: Context,
        to: PrivilegedMode,
        id: Long = 0L,
        trigger: String = com.baba.callvault.utils.SetupSnapshot.triggerOf(Throwable().stackTrace),
    ): Teardown {
        check(ModeSwitchRunner.holdsLock()) { "switchTo runs only inside ModeSwitchRunner's transaction" }
        val from = AppPreferences(context).getPrivilegedMode()
        if (BackendChoice.toTearDown(from, to) == null) {
            SetupLog.d(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_MODE_UNCHANGED, Arg.code(to)))
            return Teardown.Done()
        }
        ModeSwitchRunner.enterPhase(context, id, SwitchPhase.TEARDOWN, to, ModeSwitchRunner.TEARDOWN_BOUND_MS)
        val teardown = tearDownForSwitch(context, from, to, id)
        if (teardown is Teardown.Aborted) return teardown
        return Teardown.Done(writeModeAfterTeardown(context, from, to, trigger))
    }

    /**
     * The teardown of the mode being left. Its recording check is the switch gate read at the act, after every lock wait (§14.1, H3):
     * any refusal, a lock that times out, or a `destroy()` that does not answer within [DESTROY_CAP_MS] aborts, and nothing is written.
     */
    private fun tearDownForSwitch(context: Context, from: PrivilegedMode, to: PrivilegedMode, id: Long): Teardown {
        // Stop the keep-alive BEFORE tearing anything down, not after.
        //
        // It watches for binder death and relaunches our daemon *immediately* on that signal — which is
        // exactly what the teardown below produces. Measured on the OP9 entering Shizuku mode: the
        // daemon was destroyed at 47.350, the keep-alive saw the death and relaunched it at 47.466, our
        // daemon delivered its binder at 47.752, Shizuku's service started at 48.039, and our daemon's
        // killStaleRecorders then killed Shizuku's service at 48.098. The app settled in SHIZUKU mode
        // with our own ADB daemon serving it — the mirror image of the bug fixed yesterday, and just as
        // silent, because a recorder *was* running and everything reported success.
        //
        // In both directions: in Shizuku mode the keep-alive hosts app-call detection, and the death
        // of the Shizuku service being retired would otherwise send it straight back to Shizuku.
        runCatching { DaemonKeepAliveService.stop(context) }
            .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_KEEP_ALIVE_STOP_TEARDOWN_FAILED, Arg.failure(it))) }
        val reason = DropReasons.belongsTo(from, to)
        return when (BackendChoice.toTearDown(from, to)) {
            BackendChoice.ADB -> {
                SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_LEAVING_STANDALONE))
                val host = RecorderConnection.service
                gateRefusal(context, host)?.let { return it }
                ModeSwitchRunner.enterPhase(context, id, SwitchPhase.RETIRING, to, ModeSwitchRunner.TEARDOWN_BOUND_MS)
                if (!destroyBounded(host)) return endWedgedDaemon(context)
                awaitTeardown(reason)
                Teardown.Done()
            }
            BackendChoice.SHIZUKU -> {
                SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_LEAVING_SHIZUKU))
                underShizukuLock(SetupLines.RB_LOCK_RETIRE_FOR_SWITCH,
                    otherwise = Teardown.Aborted(ModeSwitchResult.RefusedBusy, SafeLine.of(SwitchLines.SW_REASON_SHIZUKU_LOCK))) {
                    // Read at the act, after the lock wait: the host held NOW, whoever delivered it.
                    val host = RecorderConnection.service
                    gateRefusal(context, host)?.let { return@underShizukuLock it }
                    ModeSwitchRunner.enterPhase(context, id, SwitchPhase.RETIRING, to, ModeSwitchRunner.TEARDOWN_BOUND_MS)
                    if (!destroyBounded(host)) {
                        // Its own mode's host, and the mode is unchanged: Shizuku ends the wedged process; the next bind replaces it.
                        runCatching { ShizukuBackend.stop(remove = true) }
                        return@underShizukuLock Teardown.Aborted(ModeSwitchResult.OldRecorderDidNotStop, SafeLine.of(SwitchLines.SW_REASON_DESTROY_NO_ANSWER))
                    }
                    runCatching { ShizukuBackend.stop(remove = true) }
                        .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_STOP_SHIZUKU_FAILED, Arg.failure(it))) }
                    awaitTeardown(reason)
                    Teardown.Done()
                }
            }
            null -> Teardown.Done()
        }
    }

    /**
     * r2 (general M1): a built-in daemon that did not answer `destroy()` while the gate saw no call. Ended by pid through the
     * launcher's re-verified clear (a daemon whose session file is still growing is spared), then dropped, so the switch's own
     * keep-alive start launches a fresh daemon and "CallVault is starting it again" is true. Without this the wedged binder stayed
     * held: the launcher answered "already connected" for ever, and every later switch hung on the same busy slots.
     */
    private fun endWedgedDaemon(context: Context): Teardown.Aborted {
        val ended = runCatching { RecorderServerLauncher.clearStaleDaemonsForSwitch(context) }
            .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_WEDGED_CLEAR_FAILED, Arg.cls(it))) }
            .getOrDefault(false)
        if (!ended) {
            return Teardown.Aborted(ModeSwitchResult.OldRecorderMayBeRecording, SafeLine.of(SwitchLines.SW_REASON_DESTROY_STILL_GROWING))
        }
        RecorderConnection.forceClear(DropReasons.wedgedEndedByPid())
        return Teardown.Aborted(ModeSwitchResult.OldRecorderDidNotStop, SafeLine.of(SwitchLines.SW_REASON_DESTROY_ENDED_BY_PID))
    }

    private fun gateRefusal(context: Context, host: IRecorderService?): Teardown.Aborted? {
        val gate = ModeSwitchGate.check(context, host)
        if (gate.passes) return null
        val result = if (gate == GateResult.REFUSED_CALL) ModeSwitchResult.RefusedCall else ModeSwitchResult.RefusedUnknown
        return Teardown.Aborted(result, SafeLine.of(SwitchLines.SW_REASON_GATE, Arg.code(gate)))
    }

    /** `destroy()` = stop + exit, bounded (§15.2). False only when it did not answer in time; a throw means the host is gone. */
    private fun destroyBounded(host: IRecorderService?): Boolean {
        if (host == null) return true
        // A slot still held by an earlier hung destroy is waited for briefly; still held = no answer, like a timeout.
        val r = BoundedCall.run(BoundedName.SWITCH_DESTROY, DESTROY_CAP_MS, log = { SetupLog.w(SetupTag.RECORDER_BACKEND, it) }, queueMs = DESTROY_QUEUE_MS) { host.destroy() }
        return r !is BoundedResult.TimedOut && r !is BoundedResult.Busy
    }

    /** Everything after a completed teardown: the mode write and what follows it. Returns N2-071's "our listener is open". */
    private fun writeModeAfterTeardown(context: Context, from: PrivilegedMode, to: PrivilegedMode, trigger: String): Boolean {
        writeMode(context, from, to, trigger)
        // A Wireless debugging switch CallVault itself turned on for the built-in mode is released now (BabApps #424), by the normal rules.
        if (from == PrivilegedMode.STANDALONE && to.needsShizuku) {
            runCatching { com.baba.callvault.integrations.adb.ModeChangeWdRelease.onEnteredShizukuMode(context) }
                .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_WD_RELEASE_SWITCH_FAILED, Arg.failure(it))) }
        }
        if (to.needsShizuku) {
            com.baba.callvault.integrations.adb.KeepPaired.logLeftAsIs(
                com.baba.callvault.integrations.adb.KeepPaired.systemLimit(context),
                com.baba.callvault.integrations.adb.KeepPaired.memory(context),
            )
        }

        // Entering Shizuku mode starts from a clean slate: drop any existing user-service record so the
        // next bind spawns a FRESH process running current code. A daemon(true) service survives app
        // updates, and an old one cannot clean up after itself — it predates the code that knows how —
        // so asking it to is useless. Done only on entering the mode, never on an ordinary start, which
        // would kill a warm recorder (possibly mid-call) for no reason.
        if (to.needsShizuku) {
            runCatching { ShizukuBackend.stop(remove = true) }
                .onFailure { SetupLog.d(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_NO_PREVIOUS_SERVICE, Arg.failure(it))) }

            // Stopped a second time, deliberately. The stop that matters happens before the teardown
            // above, so nothing can resurrect the daemon mid-switch; this one catches a keep-alive that
            // started again in between (it only checks the mode in onStartCommand, so one already
            // running when the switch happens never notices on its own). Stopping is idempotent, and
            // the cost of missing it is a foreground service polling for a daemon that must not exist.
            runCatching { DaemonKeepAliveService.stop(context) }
                .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_KEEP_ALIVE_STOP_FAILED, Arg.failure(it))) }
        }
        reconcile(context, to)
        return if (to.needsShizuku) listenerLeftOpen(context) else false
    }

    /** The mode write, its setup-journal line, and the Shizuku counters' reset (§3.4), shared by the switch and the restore. */
    /**
     * @param trigger who asked, taken where the switch was requested (the transaction's own thread knows nothing of the screen).
     * @param restoreId the switch's id when this write is the restore after a switch that did not come up; the line then says that instead of a trigger.
     */
    private fun writeMode(context: Context, from: PrivilegedMode, to: PrivilegedMode, trigger: String, restoreId: Long? = null) {
        AppPreferences(context).setPrivilegedMode(to)
        // G04-D (§5): a pending close of the off-Wi-Fi listener asked for under the old mode is dropped, never run, in the new one.
        com.baba.callvault.integrations.adb.TransportGenerationStore(context).bump()
        // Who changed the mode and when, in the always-on setup journal (BabApps item 92: the reporter's log
        // showed Shizuku mode on 10-22 and standalone by 11-15, with nothing saying how it got there).
        SetupLog.i(
            SetupTag.SETUP_MODE,
            if (restoreId != null) SafeLine.of(SetupLines.RB_MODE_CHANGE_RESTORE, Arg.code(from), Arg.code(to), Arg.seq(restoreId))
            else ModeChangeTrigger.of(trigger).let { known ->
                if (known != null) SafeLine.of(SetupLines.RB_MODE_CHANGE, Arg.code(from), Arg.code(to), Arg.code(known))
                else SafeLine.of(SetupLines.RB_MODE_CHANGE_UNLISTED, Arg.code(from), Arg.code(to), Arg.count(trigger.substringBefore('.').length))
            },
        )
        ShizukuCounters.resetForModeChange()
        lastShizukuBind = null
    }

    /**
     * Turn off what the new mode cannot honour, rather than leaving switches on that promise
     * something they cannot deliver. Two of them (resilient recording, VoIP) previously produced
     * silent EMPTY recordings when the mode could not deliver, which is the worst possible shape
     * for a call recorder to fail in.
     * Put back what a previous switch took away, now that this mode can honour it again. Only ever
     * switches WE turned off, so the round trip is lossless without ever enabling something the user
     * turned off themselves. Before this, trying Shizuku once and coming straight back left resilient
     * recording, VoIP and offline recording off for good, and nothing said so.
     */
    private fun reconcile(context: Context, to: PrivilegedMode) {
        val prefs = AppPreferences(context)
        val restored = prefs.restoreWhatModeCanDoAgain(to)
        if (restored.isNotEmpty()) {
            SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_TURNED_BACK_ON, Arg.code(to), Arg.list(restored.map { Arg.code(it) }, ListSep.COMMA)))
        }

        val turnedOff = prefs.disableWhatModeCannotDo(to)
        if (turnedOff.isNotEmpty()) {
            SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_TURNED_OFF, Arg.code(to), Arg.list(turnedOff.map { Arg.code(it) }, ListSep.COMMA)))
        }
        // App calls switched by the reconcile take the ring listener's approval with them (review C19).
        com.baba.callvault.services.recording.VoipRingListenerAccess.syncIfAffected(context, restored + turnedOff)
        SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_MODE_IS_NOW, Arg.code(to)))
    }

    /**
     * N2-071 (§3.5): entering Shizuku with OUR off-Wi-Fi listener open. Nothing is closed (closing restarts adbd, which stops a
     * non-root Shizuku, device-quirks C56); the dialog and the timeline say so. An unreadable state claims nothing.
     */
    private fun listenerLeftOpen(context: Context): Boolean {
        val open = runCatching { com.baba.callvault.integrations.adb.AdbShell.isOwnLoopbackListenerOpen(context) }
        open.exceptionOrNull()?.let {
            SwitchLog.line(context, SafeLine.of(SwitchLines.SW_BU_LISTENER_UNREADABLE, Arg.cls(it)))
            return false
        }
        if (open.getOrDefault(false)) {
            SwitchLog.line(context, SafeLine.of(SwitchLines.SW_BU_LISTENER_OPEN))
            return true
        }
        return false
    }

    /**
     * The restore's teardown of a target that did not come up (§14.2 step 2-3, §15.4 R2-M4). No call gate: a call is the reason to
     * restore. A late target recorder that is recording, or does not answer, is kept (returned); otherwise it is stopped, under the
     * Shizuku lock for a Shizuku target, and null is returned.
     */
    internal fun tearDownTargetForRestore(context: Context, target: PrivilegedMode): ModeSwitchResult? {
        check(ModeSwitchRunner.holdsLock()) { "the restore runs only inside ModeSwitchRunner's transaction" }
        runCatching { DaemonKeepAliveService.stop(context) }
            .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_KEEP_ALIVE_STOP_RESTORE_FAILED, Arg.failure(it))) }
        val reason = DropReasons.switchDidNotComeUp(target)
        if (!target.needsShizuku) return stopLateTarget(RecorderConnection.service, reason)
        var locked = false
        val kept = underShizukuLock(SetupLines.RB_LOCK_STOP_TARGET, otherwise = null) {
            locked = true
            val kept = stopLateTarget(RecorderConnection.service, reason)
            // The pending bind (or a delivered host) goes through Shizuku, inside the lock (R2-M4).
            if (kept == null) runCatching { ShizukuBackend.stop(remove = true) }
            kept
        }
        // Not stopped: the transaction now ends in the source mode, so any late Shizuku delivery is refused and removed (MED-4).
        if (!locked) SwitchLog.line(context, SafeLine.of(SwitchLines.SW_BU_RESTORE_LOCK_TIMED_OUT))
        return kept
    }

    private fun stopLateTarget(late: IRecorderService?, reason: SafeLine): ModeSwitchResult? {
        if (late != null) {
            when (ModeSwitchGate.hostRecording(late)) {
                true -> return ModeSwitchResult.TargetLateRecording
                null -> return ModeSwitchResult.TargetLateUnknown
                // Idle: stopped. A destroy that does not answer is left to Shizuku's removal (Shizuku target) or the next host's
                // stale clear (built-in target); the restore goes on either way, because calls need the source back.
                false -> destroyBounded(late)
            }
        }
        awaitTeardown(reason)
        return null
    }

    /** The restore's mode write, reconcile and counter reset (§14.2 step 3), and #424's release when it lands back in Shizuku. */
    internal fun writeModeForRestore(context: Context, target: PrivilegedMode, source: PrivilegedMode, id: Long) {
        check(ModeSwitchRunner.holdsLock()) { "the restore runs only inside ModeSwitchRunner's transaction" }
        writeMode(context, target, source, trigger = "", restoreId = id)
        if (target == PrivilegedMode.STANDALONE && source.needsShizuku) {
            runCatching { com.baba.callvault.integrations.adb.ModeChangeWdRelease.onEnteredShizukuMode(context) }
                .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_WD_RELEASE_RESTORE_FAILED, Arg.failure(it))) }
        }
        reconcile(context, source)
    }

    /**
     * Whether the chosen mode can actually serve a recorder right now, without starting anything.
     *
     * What the status row on Settings reports. Standalone's readiness is a whole wizard's worth of
     * state and is reported elsewhere; this answers only the Shizuku half honestly.
     */
    fun shizukuStatus(context: Context): ShizukuStatus = ShizukuStatusRead.status(context) // bounded and cached, never a main-thread wait (BabApps #505)

    private fun ensureShizukuRunning(context: Context, bindWaitMs: Long, isCall: Boolean, caller: BringUpCaller): ShizukuBind {
        threadShizukuBind.set(null)
        val bind = try {
            underShizukuLock(SetupLines.RB_LOCK_START, otherwise = ShizukuBind.LockTimedOut, stop = BringUpDeadline.current(), otherwiseStopped = ShizukuBind.StoppedByCall) {
                ensureShizukuRunningLocked(context, bindWaitMs)
            }
        } catch (t: Throwable) {
            // A bring-up that threw has no outcome; the earlier one (a spare) must not stand for it (r1).
            lastShizukuBind = null
            threadShizukuBind.set(null)
            throw t
        }
        lastShizukuBind = bind
        threadShizukuBind.set(bind)
        ShizukuRecorderHealth.onBindOutcome(bind)
        // G06-D (#367): the streak of READY binds that delivered no binder; one always-on line at the third, the fact behind G07's alert.
        listOfNotNull(ShizukuBindTold.onBindOutcome(bind), com.baba.callvault.services.recording.ShizukuNoBinderStreak.onBindOutcome(bind, bindWaitMs)).forEach { runCatching { timeline(context, it) } }
        if (bind == ShizukuBind.ReadyBound && !isCall) {
            runCatching { RecorderStartupTrace.readOrDefer(context, RecorderConnection.service, caller) { timeline(context, it) } }
                .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_START_TRACE_THREW, Arg.cls(it))) }
        }
        return bind
    }

    /** The mode, re-read at the act (W3-G05 §14.4): a bring-up that waited on the lock while a switch left Shizuku binds nothing. */
    private fun stillShizuku(context: Context): Boolean = savedMode(context)?.needsShizuku == true

    /**
     * The clock and the sleep of the Shizuku bring-up's wait for a binder: seams, so a test moves a fake clock instead of waiting (a
     * Robolectric clock does not follow `Thread.sleep`). Production reads the elapsed-realtime clock, the same one [ShizukuBackend] stamps
     * a binding with.
     */
    @Volatile internal var shizukuClock: () -> Long = { SystemClock.elapsedRealtime() }
    @Volatile internal var shizukuSleep: (Long) -> Unit = { Thread.sleep(it) }

    /** Puts the Shizuku wait's clock and sleep back to the real ones (tests). */
    internal fun resetShizukuWaitSeams() {
        shizukuClock = { SystemClock.elapsedRealtime() }
        shizukuSleep = { Thread.sleep(it) }
    }

    /** The launcher's own spare rule for a Shizuku bind: false when the host is recording the call in progress and was left alone. */
    private fun mayBindOverRunningHost(context: Context): Boolean =
        runCatching { StaleDaemonClearing.clear(ShizukuSpareEnv(context)) }
            .onFailure { SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_SHIZUKU_SPARE_CHECK_FAILED, Arg.failure(it))) }
            .getOrDefault(true)

    private fun ensureShizukuRunningLocked(context: Context, bindWaitMs: Long): ShizukuBind {
        if (!stillShizuku(context)) return ShizukuBind.ModeChanged
        val installedApk = context.applicationInfo.sourceDir
        // retireIfStale also drops a holder whose binder is already dead, and answers "not stale" for it; so the
        // connection is asked again after it, or a call starting at that instant was told a recorder was up (C66).
        if (RecorderConnection.isConnected && !retireIfStale(installedApk) && RecorderConnection.isConnected) {
            SetupLog.d(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_ALREADY_CONNECTED))
            return if (stillShizuku(context)) ShizukuBind.ReadyBound else ShizukuBind.ModeChanged
        }

        val status = ShizukuStatusRead.statusBounded(context) // the call path: bounded, never a main-thread guess
        if (status != ShizukuStatus.READY) {
            SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_SHIZUKU_NOT_READY, Arg.code(status)))
            return ShizukuBind.NotReady(status)
        }

        // W3-G05 §14.3 (N2-014, #238): no binder is held, and the host a bind would hand back may be of ANOTHER version, which Shizuku
        // replaces (its destroy ends a recording with a tail). If that host is recording the call in progress, the launcher's own spare
        // rule leaves it alone: no bind, and the call's capture stands down quietly. The same version is adopted by the bind as before.
        // Not covered: a host from 2.5.1 or older never wrote the session record, so there is no growing file to see; the bind replaces
        // it and a call in progress at that one update splits into two files (W3-G17 §U3, a device run settles it; not "nothing lost").
        // A fact that cannot be read leaves today's behaviour (bind) and is said; it never throws into the call path.
        if (ShizukuHostVersion.changed(context) && !mayBindOverRunningHost(context)) {
            SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_SHIZUKU_SPARED))
            return ShizukuBind.SparedRecordingHost
        }

        var started = ShizukuBackend.start()
        if (started !is ShizukuStart.Bound) return ShizukuBind.StartFailed

        // The bind is asynchronous: Shizuku starts the process, then calls back. Poll the holder the
        // callback fills, exactly as the ADB path polls for its pushed binder.
        // N2-016 (W3-G05 §5.3): a binding that was asked for earlier and has delivered nothing is waited for until ITS OWN answer window
        // ends (it may be longer than this caller's own wait), then bound fresh ONCE; a fresh bind keeps the caller's own wait.
        var deadline = started.ownWindowEndsAtMs ?: (shizukuClock() + bindWaitMs)
        var rebound = false
        var retirements = 0
        val callStop = BringUpDeadline.current()
        while (true) {
            // A call's STOP ends the wait at this slice (W3-G05 §5.3): the start is for a call that is over, so nothing more is bound.
            if (callStop()) {
                SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_SHIZUKU_STOPPED_BY_CALL))
                return ShizukuBind.StoppedByCall
            }
            if (shizukuClock() >= deadline) {
                if (rebound || (started as? ShizukuStart.Bound)?.ownWindowEndsAtMs == null) break
                rebound = true
                SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_SHIZUKU_REBOUND))
                started = ShizukuBackend.start()
                if (started !is ShizukuStart.Bound) return ShizukuBind.StartFailed
                deadline = shizukuClock() + bindWaitMs
                continue
            }
            // Asked BEFORE killStaleRecorders, which is the whole point: a stale host told to clear the
            // others kills the fresh one. Bounded, so a phone that keeps handing back a stale host ends
            // in an honest "no recorder" rather than in a loop.
            if (RecorderConnection.isConnected && retireIfStale(installedApk)) {
                if (++retirements > MAX_STALE_RETIREMENTS) return ShizukuBind.StaleRetiredOut
                started = ShizukuBackend.start()
                if (started !is ShizukuStart.Bound) return ShizukuBind.StartFailed
                deadline = started.ownWindowEndsAtMs ?: (shizukuClock() + bindWaitMs) // the replacement gets a whole window, not what is left of the old one
                continue
            }
            if (RecorderConnection.isConnected) {
                // Our own detached ADB daemon survives the app and is not stopped by anything here —
                // so without this, both backends run and either may hold the binder the app talks to.
                // Measured on the OP9: an app in Shizuku mode recorded through the leftover daemon.
                // Always on (G06-A r2): the Shizuku host's clear result, like the standalone bring-up's.
                RecorderConnection.service?.let { clearLeftovers(it) }
                    ?.let { runCatching { timeline(context, SafeLine.of(SwitchLines.SW_BU_SHIZUKU_START, Arg.line(it))) } }
                return if (stillShizuku(context)) ShizukuBind.ReadyBound else ShizukuBind.ModeChanged
            }
            shizukuSleep(POLL_MS)
        }
        SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_SHIZUKU_BIND_TIMEOUT, Arg.ms(bindWaitMs)))
        return ShizukuBind.BindTimedOut
    }
}
