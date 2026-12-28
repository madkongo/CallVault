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
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.integrations.adb.UsbDefaultConfig
import com.baba.callvault.services.recording.AppPauseWatch
import com.baba.callvault.services.recording.OrphanRecorderSession
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import com.baba.callvault.utils.safelog.templates.SwitchLines
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.utils.safelog.templates.RecorderLines

/**
 * CallVault Plan 5, Task 4 — PRODUCTION launcher for the persistent privileged recorder daemon.
 *
 * Detached-launches [RecorderServer] (shell uid 2000, no Activity) over the app's embedded ADB shell
 * using the proven `setsid sh -c 'CLASSPATH=<apk> exec app_process / <fqcn> <args>'` technique so the
 * daemon survives Wireless debugging being turned OFF. The daemon then pushes its [IRecorderService]
 * binder to the exported [RecorderBinderProvider], which populates [RecorderConnection]; this launcher
 * polls that holder until the binder arrives (or the timeout elapses).
 *
 * Mirrors the launch+drain style of the proven spike
 * [com.baba.callvault.persistserver.PersistDaemonLauncher.launch]: open the shell, drain
 * stdout briefly so the command is delivered, close, then poll the connection holder. The detached
 * daemon's own stdio is `/dev/null`, so the drain only captures the launching shell's exit.
 */
object RecorderServerLauncher {


    /** Fully-qualified class name app_process invokes (its `static void main(String[])`). */
    private const val DAEMON_FQCN = "com.baba.callvault.server.RecorderServer"

    /**
     * Seconds the launching shell stays alive (a trailing `sleep`) AFTER backgrounding the daemon.
     * CRITICAL for the embedded-ADB transport: unlike laptop `adb shell`, libadb closes the shell
     * stream almost immediately (~30ms), and adbd then kills the just-spawned child before `app_process`
     * has loaded the APK + reparented to init — so the daemon never comes up. Keeping the parent shell
     * alive past app_process startup lets the daemon fully detach before the stream closes. (Proven gap:
     * the identical command works from laptop adb, which holds the stream open longer.)
     * NOTE: must be declared BEFORE [PRIMARY_CMD_FORMAT] — Kotlin const interpolation needs it initialised.
     */
    private const val LAUNCH_KEEPALIVE_SEC = 3

    /**
     * How long to block-drain the launching shell. Must exceed [LAUNCH_KEEPALIVE_SEC] so we hold the
     * stream open for the whole keep-alive window (the read returns EOF when the shell's sleep ends).
     */
    private const val DRAIN_BUDGET_MS = 4000L

    /**
     * Kills any already-running [RecorderServer] daemon before launching a fresh one. The daemon is a
     * detached shell-uid `app_process` reparented to init, so it SURVIVES app uninstall/update — without
     * this, stale OLD-code daemons accumulate across reinstalls/updates and orphan until reboot.
     *
     * Uses `pgrep -f` (a single fast kernel scan) — the previous `for d in /proc/[0-9]*; do grep …`
     * loop forked a `grep` per process and measured **~25 s** on this device, dwarfing the whole rest of
     * a relaunch (the dominant chunk of the post-death "starting up" window a call races). pgrep is ~70 ms.
     *
     * Narrowed to THIS app's install directory ([OwnDaemonPattern], W3-G13 §4.1): another build's daemon is not ended.
     * Self-exclusion: the FQCN is written `Recorder[S]erver` so this command's OWN cmdline (which contains
     * the literal `Recorder[S]erver`) does NOT match the regex, while a real daemon's cmdline
     * (`…RecorderServer …`) does. Run only on the launch path (binder not connected), and only AFTER
     * [AdbShell.waitForShellReady] confirms the shell answers, so pgrep can't hang mid-restart.
     */
    private val KILL_STALE_CMD = OwnDaemonPattern.killStale(com.baba.callvault.BuildConfig.APPLICATION_ID)

    /**
     * Same scan as [KILL_STALE_CMD] without the kill: one `<pid> <argv...>` line per match (the argv tells a recorder host
     * from the adb launcher shell, see [RecorderProcessFilter]) and a closing marker, so a cut-short read is not taken for
     * "no daemon".
     */
    private val LIST_DAEMONS_CMD = OwnDaemonPattern.listDaemons(com.baba.callvault.BuildConfig.APPLICATION_ID, StaleDaemonPolicy.END_MARKER)

    /**
     * Below this device uptime, a reboot has just cleared every process, so no stale/orphaned daemon
     * can exist — [killStaleDaemons] would only burn a shell round-trip on the latency-critical
     * post-boot cold start. Stale daemons only accumulate from reinstall-over WITHOUT a reboot, which
     * happens at much higher uptimes.
     */
    private const val RECENT_BOOT_GRACE_MS = 90_000L

    /** How long a spared daemon gets to deliver its binder before the launcher gives up for this round. */
    private const val SPARED_WAIT_MS = 4_000L

    /** Gap between the two staging-file size reads when its modification time is old. */
    private const val STAGING_REREAD_MS = 1_000L

    /** Poll interval while waiting for the daemon to deliver its binder to [RecorderConnection]. */
    private const val POLL_INTERVAL_MS = 150L

    /**
     * How many launch attempts to make. The wireless embedded-ADB link is flaky ("Stream closed"),
     * and a single openShell can silently fail to deliver the command, so we retry with a fresh
     * connection between attempts.
     */
    private const val MAX_LAUNCH_ATTEMPTS = 3

    /** Per-attempt budget to wait for the loopback shell to actually answer (adbd finishing a restart). */
    private const val SHELL_READY_TIMEOUT_MS = 6_000L

    /**
     * Hard bound on the opportunistic USB-default refresh in [applyWdPolicy]. Generous for a local
     * `dumpsys` (normally milliseconds) but small enough that a wedged ADB stream cannot delay the start
     * of a recording — an unbounded read there loses the entire call.
     */
    private const val USB_REFRESH_TIMEOUT_MS = 1_500L

    /**
     * Ensures the privileged recorder daemon is running and its binder is available in
     * [RecorderConnection]. Call OFF the main thread (does ADB network I/O and polls/sleeps).
     *
     * Fast path: if [RecorderConnection.isConnected] is already true, returns true immediately.
     * Otherwise it makes up to [MAX_LAUNCH_ATTEMPTS] launch attempts: ensure the embedded ADB
     * connection, detached-launch [RecorderServer], then poll [RecorderConnection.isConnected] for a
     * slice of [timeoutMs]. The detached `&` launch makes the launching shell exit immediately, so a
     * "Stream closed" while draining is EXPECTED and is NOT treated as failure — the real success
     * signal is the binder arriving. If an attempt does not connect, the connection may be stale, so
     * we [AdbShell.forceReconnect] before retrying.
     *
     * @param context   App context; its `applicationInfo.sourceDir` (the installed APK) is the CLASSPATH.
     * @param launch    this run's own [LaunchContext] (G06-A): who asked, whether it launched, whether it spared a daemon.
     * @param timeoutMs Total budget to wait for the daemon's binder across all attempts.
     * @return true if the daemon's binder is available in [RecorderConnection] (already or after launch).
     *
     * **Serialised** on [AdbShell.heavyAdbLock] (once `@Synchronized`): serialise launch attempts. STANDBY and START_RECORDING (and boot) can call this
     * near-simultaneously; without serialisation the concurrent runs call disconnect()/reconnect on each
     * other mid-connect and spawn duplicate daemons — observed to thrash the embedded ADB connection into
     * a "Stream closed" state. One launch at a time; the second caller sees the connected binder and returns.
     */
    // 24s total / 3 attempts = 8s per attempt. The old 12s (=4s/attempt) was shorter than the daemon's
    // cold-start, so attempt 1 ALWAYS timed out and we burned ~8s before even retrying — the biggest
    // avoidable chunk of the post-reap "starting up" window a call races. 8s comfortably covers a cold boot.
    fun ensureServerRunning(context: Context, launch: LaunchContext, timeoutMs: Long = 24_000): Boolean =
        // Serialize with the update installer (and other daemon launches) on the shared ADB lock, so
        // a launch's reconnect/WD-toggle never tears down an in-flight update install stream.
        // The only waiting entry (G06-A). A call's start passes its own stop (BringUpDeadline, G06-B): a STOP ends the wait within
        // one slice and onBusy says so. Every other caller passes none and waits for the holder exactly as the old monitor did.
        AdbShell.heavyAdbLock.withLockWaiting(
            "the daemon launch",
            // A call's stop, or (BabApps #496) the pairing refresh's own: its relaunch never holds up a call's bring-up on this lock.
            stop = BringUpDeadline.current().let { call -> RelaunchLockStop.current().let { refresh -> { call() || refresh() } } },
            onBusy = { holder ->
                // The pairing refresh's own stop (a call arrived) ended this wait while no call's STOP did: a call that joined this run runs for itself.
                if (RelaunchLockStop.current()() && !BringUpDeadline.current()()) launch.stoppedByRefresh = true
                SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_LOCK_HELD, if (holder == null) Arg.line(SafeLine.of(SetupLines.LA_LOCK_HELD_SOMEONE)) else Arg.threadName(holder)))
                launch.lastFailedStep = LaunchFailedStep.LOCK_NOT_TAKEN
                timeline(context, SafeLine.of(SwitchLines.SW_L_LOCK_NOT_TAKEN, Arg.code(launch.caller), Arg.code(launch.lastFailedStep)))
                false
            },
        ) {
            // Holds the Wireless-debugging lease across the whole launch. Without it, a settings screen
            // finishing its USB probe could switch WD off midway through — and switching it off drops
            // the embedded ADB connection this launch is running on.
            AdbShell.asAdbUser(context, "the daemon launch") { ensureServerRunningLocked(context, launch, timeoutMs) }
        }

    /**
     * W3-G05 §6 (G05-B): the mode, re-read right before the offline re-arm. Arming restarts adbd, which stops a non-root Shizuku, so
     * anything but a readable built-in mode (Shizuku, or unreadable: [savedMode] null) arms nothing and says so; the attempt stays
     * unconnected and retries or gives up as before.
     */
    private fun modeStillBuiltIn(context: Context, n: Int): Boolean {
        val mode = savedMode(context)
        if (mode != null && !mode.needsShizuku) return true
        timeline(context, SafeLine.of(SwitchLines.SW_L_NOT_REARMING, Arg.seq(n), if (mode == null) SwitchWords.word(SwitchLines.SW_L_UNREADABLE) else Arg.code(mode)))
        return false
    }

    /** The launcher's one door to the app's always-on transport timeline (this file runs in the app process, never in the daemon). */
    private fun timeline(context: Context, line: SafeLine) = TransportTimeline.event(context, line)

    /**
     * M2: one always-on line when the held binder is dead and is dropped; nothing when it is alive or absent.
     *
     * BOUND (Kotlin L2): `isBinderAlive` is a liveness read, not a transaction, so it cannot wait on a frozen or hung recorder while
     * this holds the heavy ADB lock. For a proxy it ends in `BpBinder::isBinderAlive()`, which returns the proxy's own `mAlive` flag
     * (cleared when the kernel delivers the death notice) without any IPC: AOSP frameworks/native/libs/binder/BpBinder.cpp, reached
     * through `android_os_BinderProxy_isBinderAlive` in frameworks/base/core/jni/android_util_Binder.cpp. Its cost is one JNI call
     * and a field read. (`pingBinder()` is the call that transacts; it is deliberately not used here.) Unreadable means alive:
     * today's reuse. A binder that dies after this read is caught by the per-path re-verify right before the start (W3-G06 §2.4,
     * PathReverify).
     */
    private fun dropDeadHeldBinder(context: Context) {
        val held = RecorderConnection.service?.asBinder() ?: return
        val forcedDead = DebugFaults.current().has(DebugFaults.Fault.BRINGUP_DEAD_REUSE) // run D2
        if (!forcedDead && runCatching { held.isBinderAlive }.getOrDefault(true)) return
        timeline(context, SafeLine.of(SwitchLines.SW_L_HELD_DEAD))
        RecorderConnection.forceClear(DropReasons.heldDeadLaunch())
    }

    private fun ensureServerRunningLocked(context: Context, launch: LaunchContext, timeoutMs: Long): Boolean {
        // Sweep M2 (the twin of Shizuku's C66): `isConnected` is only "a binder is held". A recorder that died before its death
        // notice arrived was reused here, and the call's first binder call failed. A held binder that reads dead is dropped and
        // this run launches. `isBinderAlive` can go stale the other way (alive, then dies), which the per-path re-verify covers.
        DebugFaults.current().let { f ->
            // Run E5: a launch that crosses no boundary for this long (the keep-alive must cut it 45 s after its last stamp).
            if (f.has(DebugFaults.Fault.BRINGUP_NO_PROGRESS)) runCatching { Thread.sleep(f.ms(DebugFaults.Fault.BRINGUP_NO_PROGRESS)) }
        }
        dropDeadHeldBinder(context)
        if (RecorderConnection.isConnected) {
            SetupLog.d(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_ALREADY_CONNECTED))
            // On a phone seen pausing the app, skip the advisory USB-default refresh: this is the start of a
            // call, and an Honor BVL-N59 paused the app inside it and lost the call (2026-11-05). Every other
            // phone refreshes as before; launches, Settings and setup refresh it too.
            applyWdPolicy(context, refreshUsbDefault = !AppPauseWatch.preferRecorderCapture(context))
            return true
        }

        // A daemon that outlived the app (Active apps -> Stop) hands its binder over when our process starts. Give it a
        // moment before going to ADB, which kills that daemon and cannot launch another away from Wi-Fi (BabApps item 115).
        when (awaitLiveDaemon()) {
            Poll.CONNECTED -> {
                applyWdPolicy(context, refreshUsbDefault = !AppPauseWatch.preferRecorderCapture(context))
                return true
            }
            // General M1: a STOP during the hand-over wait is not "none came". Launching now would go through ADB and kill the
            // outlived daemon whose hand-over may still come (BabApps item 115), for a call that is over.
            Poll.STOPPED -> return stoppedByCall(context, launch, SafeLine.of(SwitchLines.SW_L_WHERE_HANDOVER))
            Poll.NONE -> Unit
        }

        // G04-D2 §2.6: a sideload hand-over in flight is waited for (bounded, stop-aware), never cancelled here: off Wi-Fi the kill below could
        // not be followed by a launch, so cancelling would lose the calls the hand-over exists to save.
        val handoverEntered = SideloadHandover.inFlight()
        val handoverWaitStart = SystemClock.elapsedRealtime()
        val handoverWait = HandoverWait.await(SideloadHandover::inFlight, { RecorderConnection.isConnected }, BringUpDeadline.current(), SystemClock::elapsedRealtime, { Thread.sleep(it) })
        // r2 M7: a wait that held the launcher (and heavyAdbLock) is always told: how long, and how it ended (connected, stopped, none, budget).
        if (handoverEntered) {
            SetupLog.i(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_WAITED_HANDOVER_RUN, Arg.ms(SystemClock.elapsedRealtime() - handoverWaitStart), Arg.code(handoverWait)))
        }
        when (handoverWait) {
            HandoverWait.Result.CONNECTED -> {
                applyWdPolicy(context, refreshUsbDefault = !AppPauseWatch.preferRecorderCapture(context))
                return true
            }
            HandoverWait.Result.STOPPED -> return stoppedByCall(context, launch, SafeLine.of(SwitchLines.SW_L_WHERE_HANDOVER))
            HandoverWait.Result.NONE, HandoverWait.Result.BUDGET -> Unit
        }

        val apk = context.applicationInfo.sourceDir
        val perAttemptMs = (timeoutMs / MAX_LAUNCH_ATTEMPTS).coerceAtLeast(2000L)

        // Always on (BabApps #95): who asked for this launch, and how long it took. A launch is rare (a cold start or a
        // recovery), so this is one line at the start and one at the end, in the file every debug report carries.
        launch.launchedThisRun = true
        val askedAt = SystemClock.elapsedRealtime()
        val caller = launch.caller
        timeline(context, SafeLine.of(SwitchLines.SW_L_REQUESTED, Arg.code(caller)))
        val ok = launchWithAttempts(context, launch, apk, perAttemptMs)
        timeline(context, SafeLine.of(SwitchLines.SW_L_FINISHED, Arg.code(caller), Arg.flag(ok), Arg.ms(SystemClock.elapsedRealtime() - askedAt), Arg.code(launch.lastFailedStep)))
        return ok
    }

    /** Waits briefly, in a young app process, for a running daemon's hand-over. True when its binder arrived. */
    private fun awaitLiveDaemon(): Poll {
        val processAgeMs = SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()
        val sawDie = RecorderConnection.sawRecorderDie
        val waitMs = DaemonReuse.waitForRedeliveryMs(processAgeMs, SystemClock.elapsedRealtime(), sawDie)
        if (sawDie && processAgeMs < DaemonReuse.FRESH_PROCESS_MS) {
            SetupLog.i(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_NOT_WAITING_HANDOVER))
        }
        if (BringUpDeadline.current()()) return Poll.STOPPED
        if (waitMs <= 0L) return Poll.NONE
        val got = pollConnected(waitMs)
        SetupLog.i(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_WAITED_HANDOVER, Arg.ms(waitMs), Arg.ms(processAgeMs), Arg.code(got)))
        return got
    }

    private fun launchWithAttempts(context: Context, launch: LaunchContext, apk: String, perAttemptMs: Long): Boolean {

        // W3-G13 §17.1, M1: attempts whose launch stream never passed the start key. After MAX-1 of them the last attempt starts the
        // fallback recorder (no key, accepted only by its launch-pid record); a phone that failed this way in this boot and app
        // version goes straight to the fallback, so the 25-30 s of retries is not paid on every launch.
        var keyFailures = KeyAttempts.initial(KeyChannelMemory.failedHere(context), MAX_LAUNCH_ATTEMPTS)
        repeat(MAX_LAUNCH_ATTEMPTS) { attempt ->
            val n = attempt + 1
            // General M1: the call's STOP ends the launch: no further attempt (each one reconnects, relaunches and clears).
            if (BringUpDeadline.current()()) return stoppedByCall(context, launch, SafeLine.of(SwitchLines.SW_L_WHERE_BEFORE, Arg.seq(n)))
            // A prior attempt's daemon may have delivered its binder late; if so, don't kill+relaunch it.
            if (RecorderConnection.isConnected) {
                SetupLog.i(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_CONNECTED_BEFORE, Arg.seq(n)))
                applyWdPolicy(context)
                return true
            }
            // (Re)establish ADB. On a retry, force a fresh connection — a stale half-dead connection
            // still reports isConnected but its openStream throws "Stream closed". This also re-enables
            // Wireless debugging if the WD policy had turned it off (needed to relaunch the daemon).
            LaunchProgress.stamp(ProgressStep.CONNECT_STARTED, n)
            // #212 (G06-C): attempt 0 on a connection this call did not make is probed below, before the launch command.
            val reused = attempt == 0 && AdbShell.hasLiveConnection(context)
            var connected = if (attempt == 0) AdbShell.ensureConnected(context)
            else AdbShell.forceReconnect(context)
            LaunchProgress.stamp(ProgressStep.CONNECT_DONE, n)
            // Offline mode: if we couldn't connect, the loopback listener is DOWN (e.g. tcpip cleared on
            // reboot). Re-ARM it (a deliberate, transient WD bootstrap) rather than run on persistent
            // Wireless Debugging — WD's adbd churn is what kills the daemon. Held under heavyAdbLock
            // (this method), so armLoopbackIfNeeded's lock is re-entrant. No-op/fast when already armed.
            if (!connected && AppPreferences(context).isOfflineRecordingEnabled()) {
                // adbd stopped: re-arming goes through mDNS, which cannot answer, so it would only burn its
                // timeout. Take the revival decision first (GH89-4); arm only if adbd is back (or unreadable).
                var mayRearm = !AdbShell.adbdPersistentlyStopped()
                if (!mayRearm) {
                    SetupLog.i(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_OFFLINE_REVIVAL, Arg.seq(n)))
                    LaunchProgress.stamp(ProgressStep.REVIVAL_STARTED, n)
                    val revival = runCatching { AdbShell.reviveAdbdIfStopped(context, "launch attempt $n (adbd stopped)") }
                        .onFailure { SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_ADBD_CHECK_FAILED, Arg.seq(n), Arg.failure(it))) }
                        .getOrNull()
                    LaunchProgress.stamp(ProgressStep.REVIVAL_DONE, n)
                    mayRearm = !AdbShell.adbdPersistentlyStopped()
                    if (!mayRearm) {
                        SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_ADBD_STILL_STOPPED, Arg.seq(n)))
                        // Always on: the decision itself is traced by AdbShell; this says what the launcher did with it.
                        runCatching {
                            timeline(
                                context,
                                SafeLine.of(
                                    SwitchLines.SW_L_REVIVAL_DECISION, Arg.seq(n),
                                    if (revival == null) SwitchWords.word(SwitchLines.SW_L_THREW) else Arg.code(revival),
                                    Arg.line(AdbShell.adbdDescribedForReport()),
                                ),
                            )
                        }
                    }
                }
                if (mayRearm && !modeStillBuiltIn(context, n)) mayRearm = false
                if (mayRearm) {
                    SetupLog.i(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_OFFLINE_REARMING, Arg.seq(n)))
                    LaunchProgress.stamp(ProgressStep.ARM_STARTED, n)
                    if (AdbShell.armLoopbackIfNeeded(context)) {
                        LaunchProgress.stamp(ProgressStep.ARM_DONE, n)
                        connected = AdbShell.ensureConnected(context)
                    }
                    LaunchProgress.stamp(ProgressStep.ARM_AND_RECONNECT_DONE, n)
                }
            }
            if (!connected) {
                launch.lastFailedStep = LaunchFailedStep.NOT_CONNECTED
                SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_NOT_CONNECTED, Arg.seq(n), Arg.seq(MAX_LAUNCH_ATTEMPTS)))
                return@repeat
            }

            // A TCP connect to loopback can succeed while adbd is still mid-restart (OnePlus restarts adbd
            // on screen transitions), so the launch command would land on a dead shell and we'd wait out
            // the whole poll for a binder that never arrives. Confirm the shell actually round-trips FIRST
            // — the daemon boots instantly once the command lands, so this turns a ~40s stall into seconds.
            // #212: a reused connection may be half dead ("Stream closed"). One 1.5 s probe answers it, and a dead one is
            // reconnected in THIS attempt instead of after the whole shell wait. A fresh connection is not probed.
            val next = ReusedConnectionProbe.next(
                reused = reused && connected,
                probe = { capMs -> AdbShell.probeShell(context, capMs) },
                reconnect = { AdbShell.forceReconnect(context) },
                stopped = BringUpDeadline.current(),
                onDead = { SetupLog.i(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_REUSED_DEAD, Arg.seq(n))) },
            )
            when (next) {
                ReusedConnectionProbe.Next.STOPPED -> return stoppedByCall(context, launch, SafeLine.of(SwitchLines.SW_L_WHERE_BEFORE, Arg.seq(n)))
                ReusedConnectionProbe.Next.NOT_CONNECTED -> {
                    launch.lastFailedStep = LaunchFailedStep.NOT_CONNECTED
                    SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_NOT_CONNECTED, Arg.seq(n), Arg.seq(MAX_LAUNCH_ATTEMPTS)))
                    return@repeat
                }
                ReusedConnectionProbe.Next.SHELL_READY -> Unit
                ReusedConnectionProbe.Next.WAIT_FOR_SHELL ->
                    if (!AdbShell.waitForShellReady(context, SHELL_READY_TIMEOUT_MS)) {
                        launch.lastFailedStep = LaunchFailedStep.SHELL_NOT_READY
                        SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_SHELL_NOT_READY, Arg.seq(n), Arg.seq(MAX_LAUNCH_ATTEMPTS)))
                        return@repeat
                    }
            }
            LaunchProgress.stamp(ProgressStep.SHELL_READY, n)

            val fallback = KeyAttempts.useFallback(keyFailures, MAX_LAUNCH_ATTEMPTS)
            val keyState = LaunchKeyState()
            // G04-D2 §2.6: a live shell is held, so this launcher can replace the recorder: a pending hand-over steps aside, now (not counted).
            SideloadHandover.launcherAboutToKill()
            val step = try { launchOnce(context, apk, n, fallback, keyState) } finally { SideloadHandover.launcherDone() }
            LaunchProgress.stamp(ProgressStep.LAUNCH_COMMAND_SENT, n)
            if (step == LaunchStep.SPARED_RECORDING_DAEMON) {
                // A daemon is recording the call in progress and was left alone (see clearStaleDaemons). Launching another
                // would put two recorders on the audio input, so stop here; its hand-over may still be on its way, and
                // the daemon sends it again when it sees this app's process die while recording.
                launch.sparedDaemon = true
                val ok = pollConnected(SPARED_WAIT_MS) == Poll.CONNECTED
                if (ok) launch.sparedDaemon = false else launch.lastFailedStep = LaunchFailedStep.SPARED_RECORDER
                SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(if (ok) SetupLines.LA_LEFT_RECORDING_ARRIVED else SetupLines.LA_LEFT_RECORDING_NOT_YET, Arg.seq(n)))
                if (ok) applyWdPolicy(context)
                return ok
            }

            when (pollConnected(perAttemptMs)) {
                Poll.CONNECTED -> {
                    SetupLog.i(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_CONNECTED_ON_ATTEMPT, Arg.seq(n)))
                    runCatching { com.baba.callvault.integrations.adb.TrustRoute.noteLaunch(context) } // BabApps #554 M-1, before any WD release
                    applyWdPolicy(context)
                    return true
                }
                Poll.STOPPED -> return stoppedByCall(context, launch, SafeLine.of(SwitchLines.SW_L_WHERE_WAIT, Arg.seq(n)))
                Poll.NONE -> Unit
            }
            launch.lastFailedStep = LaunchFailedStep.NO_BINDER
            SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_BINDER_NOT_DELIVERED, Arg.seq(n), Arg.seq(MAX_LAUNCH_ATTEMPTS), Arg.ms(perAttemptMs)))
            if (keyState.pidLinePrinted()) {
                SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.TR_LAUNCH_PID_NO_BINDER, Arg.seq(n), Arg.seq(MAX_LAUNCH_ATTEMPTS)))
                // Round 2, finding 2: a recorder that held or refused its delivery says why through its pid-named file; the app has no binder to ask.
                HeldCause.afterNoBinder(keyState.pid(), BringUpDeadline.current()) { cmd -> runShell(context, BoundedName.LAUNCHER_SCAN, cmd) }
                    ?.let { word -> com.baba.callvault.system.diagnostics.TrustLog.launchHeld(context, word) }
            }
            val failuresBefore = keyFailures
            keyFailures = KeyAttempts.afterAttempt(keyFailures, fallback, keyState)
            if (keyFailures > failuresBefore) {
                launch.lastFailedStep = LaunchFailedStep.KEY_NOT_DELIVERED
                SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.TR_NO_KEY_ATTEMPT, Arg.seq(n), Arg.seq(MAX_LAUNCH_ATTEMPTS)))
                if (KeyAttempts.remember(keyFailures, MAX_LAUNCH_ATTEMPTS)) KeyChannelMemory.markFailedHere(context)
            }
        }

        val ok = RecorderConnection.isConnected
        SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_GAVE_UP, Arg.seq(MAX_LAUNCH_ATTEMPTS), Arg.flag(ok)))
        return ok
    }

    /**
     * W3-G06 §2.9: the launcher's skipped work after a FAST call start, under the caller's lock and lease. The WD release runs only
     * while [stillLive] (the call has not ended, Kotlin M2). Returns whether the release ran.
     */
    fun applyWdPolicyAfterStart(context: Context, stillLive: () -> Boolean): Boolean {
        if (!AppPauseWatch.preferRecorderCapture(context)) refreshUsbDefaultBounded(context)
        if (!stillLive()) return false
        AdbShell.releaseWirelessDebugging(context, "the post-start work")
        return true
    }

    /**
     * Now that the daemon's binder is connected, turn Wireless debugging OFF — the daemon is commanded
     * over binder and needs no ADB until it must be relaunched (then [ensureServerRunning] re-enables WD
     * transiently). This is unconditional: "WD only when needed" is CallVault's core behaviour, not a
     * user toggle. No-op if WD is already off or WRITE_SECURE_SETTINGS is missing.
     */
    private fun applyWdPolicy(context: Context, refreshUsbDefault: Boolean = true) {
        // We still hold the ADB shell here (before WD is turned off) — opportunistically refresh the
        // USB-default cache that drives the "locking the screen may stop recording" warning.
        //
        // MUST be bounded: this runs on the critical path of STARTING A RECORDING. The dumpsys read is
        // normally instant (or fails fast with "Stream closed"), but over a half-dead ADB connection the
        // stream read BLOCKS INDEFINITELY — which silently hangs `startPipeline` and loses the whole call
        // (observed repeatedly on-device: the log stops right here and the output file stays 0 bytes).
        // The refresh is opportunistic, so a timeout simply means the cached value stays stale.
        if (refreshUsbDefault) refreshUsbDefaultBounded(context)

        // `adbd` stops when its LAST transport goes away, and the daemon is a child of an adbd shell —
        // so switching Wireless debugging off while it is the only transport kills the daemon that was
        // just launched. Measured on a Galaxy S24 FE: death 50-90 ms after each disable, then relaunch,
        // then re-enable, six times over two minutes, never reaching "ready to record". Only switch it
        // off when something else is holding adbd up.
        // Through the shared release, so the ownership rule applies here too. This used to call
        // disableWirelessDebugging directly, which is how a switch the user had turned on still went off
        // after the ownership check was added everywhere else: the launcher runs on every daemon start,
        // so it was the one path that reached the setting first (#30).
        AdbShell.releaseWirelessDebugging(context, "the daemon launch")
    }

    /**
     * Runs the opportunistic USB-default refresh with a hard time bound so it can never stall a recording.
     *
     * The read is done on a throwaway daemon thread and joined for at most [USB_REFRESH_TIMEOUT_MS]; if
     * the underlying ADB stream is wedged the thread is simply abandoned (it unblocks whenever the stream
     * finally errors) and we carry on with a stale cached value. Correctness of the recording never
     * depends on this value — it only drives an advisory UI warning.
     */
    private fun refreshUsbDefaultBounded(context: Context) {
        val worker = Thread { runCatching { UsbDefaultConfig.readIfConnected(context) } }
            .apply { isDaemon = true; name = "cv-usbdefault-refresh" }
        worker.start()
        runCatching { worker.join(USB_REFRESH_TIMEOUT_MS) }
        if (worker.isAlive) {
            // Interrupt rather than only abandon: its read waits interruptibly, and an abandoned one never ended —
            // two were still parked on the OP12 hours later.
            worker.interrupt()
            SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_USB_REFRESH_BLOCKED, Arg.ms(USB_REFRESH_TIMEOUT_MS)))
        }
    }

    /**
     * Fires the detached launch command once over the embedded ADB shell and returns as soon as the
     * daemon's binder has arrived — WITHOUT waiting out the whole keep-alive window.
     *
     * The launching shell must stay open for [LAUNCH_KEEPALIVE_SEC] so the daemon fully detaches
     * before the stream closes; we satisfy that by draining the shell on a background thread (which
     * also delivers the command). But once the binder is in [RecorderConnection] the daemon has
     * ALREADY detached, so there is no reason to keep blocking the caller. Previously this method
     * block-read the shell for the full ~3-4s keep-alive on every launch, which meant a binder that
     * arrived early (the common case) was not noticed until the drain ended — adding ~3s of dead
     * latency that could push readiness PAST the end of a short call (the "call ended before the
     * daemon was ready" abort).
     *
     * A "Stream closed" on the drain thread is expected (the `&`-backgrounded launcher shell exits at
     * once and the daemon's own stdio is /dev/null), so failures are logged at debug, not error.
     */
    private fun launchOnce(context: Context, apk: String, attempt: Int, fallback: Boolean, keyState: LaunchKeyState): LaunchStep {
        // A daemon from an earlier attempt (or a slow cold start) may have delivered its binder while this attempt was
        // connecting. Killing "stale" daemons now would kill that one, and the launch below would start a second (C39).
        if (RecorderConnection.isConnected) {
            SetupLog.i(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_BINDER_ARRIVED_PREPARING, Arg.seq(attempt)))
            return LaunchStep.BINDER_ALREADY_HERE
        }
        // Clear any stale/orphaned daemon (e.g. old code surviving a reinstall) before launching fresh,
        // so at most one daemon — matching the installed code — is ever running. Skipped shortly after
        // boot: a reboot already cleared every process, so the scan can only cost time on the
        // latency-critical first post-boot launch.
        if (SystemClock.elapsedRealtime() > RECENT_BOOT_GRACE_MS) {
            if (!clearStaleDaemons(context)) return LaunchStep.SPARED_RECORDING_DAEMON
        } else {
            SetupLog.d(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_RECENT_BOOT, Arg.ms(RECENT_BOOT_GRACE_MS)))
        }
        // W3-G13 §17.1: the start key goes on the launch stream (`exec:`, no PTY), never into the command. No key to send (the prefs cannot be
        // read) or the fallback launch: the command without the read, and for a fallback the pid record is saved BEFORE the daemon can deliver.
        val secret = if (fallback) null else RecorderTrustStore.secretOrCreate(context)
        val unproven = fallback || secret == null
        if (!fallback && secret == null) SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.TR_SECRET_UNAVAILABLE))
        if (fallback) SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.TR_FALLBACK_LAUNCH))
        val command = if (unproven) LaunchWrapper.fallback(apk) else LaunchWrapper.primary(apk)
        val stdinLine = secret?.let { LaunchWrapper.stdinLine(it, SigningCert.ownHash(context)) }
        // The record is needed only when the app can judge (it has a secret to compare with); an unreadable store accepts as today.
        val recordNeeded = fallback && RecorderTrustStore.secretIfPresent(context) != null
        if (recordNeeded) FallbackLaunchWindow.open()
        SetupLog.i(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_LAUNCH_ATTEMPT, Arg.seq(attempt), ApkKindWord.of(apk, apk)))

        // Background thread: send the command and hold the shell's stream open for the keep-alive
        // window so the daemon detaches. Owns the shell's whole lifetime; outlives this method if the
        // binder arrives first (harmless — it just finishes draining and closes).
        Thread {
            val filter = LaunchStreamFilter(secret)
            try {
                runCatching {
                    AdbShell.openExec(context, command).use { shell ->
                        keyState.opened()
                        if (stdinLine != null) shell.openOutputStream().apply { write(stdinLine.toByteArray(Charsets.UTF_8)); flush() }
                        val deadline = System.currentTimeMillis() + DRAIN_BUDGET_MS
                        shell.openInputStream().use { input ->
                            val buf = ByteArray(256)
                            val reader = LaunchOutputReader()
                            while (System.currentTimeMillis() < deadline) {
                                val read = input.read(buf)
                                if (read < 0) break
                                if (read > 0) {
                                    val passed = filter.feed(buf, read)
                                    keyState.observe(filter.pid != null, filter.noSecret, filter.pid)
                                    if (recordNeeded) FallbackRecord.save(context, filter)
                                    if (passed.isNotEmpty()) reader.feed(passed, passed.size).forEach { SetupLog.d(SetupTag.RECORDER_LAUNCHER, it) }
                                }
                            }
                            val tail = filter.finish()
                            if (recordNeeded) FallbackRecord.save(context, filter)
                            if (tail.isNotEmpty()) reader.feed(tail, tail.size).forEach { SetupLog.d(SetupTag.RECORDER_LAUNCHER, it) }
                            reader.finish().forEach { SetupLog.d(SetupTag.RECORDER_LAUNCHER, it) }
                        }
                    }
                }.onFailure { SetupLog.d(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_DRAIN_ENDED, Arg.seq(attempt), Arg.failure(it))) }
            } finally {
                keyState.drainEnded(sawPid = filter.pid != null, sawNoSecret = filter.noSecret, pid = filter.pid)
                if (filter.dropped > 0) SetupLog.w(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.TR_LAUNCH_LINE_DROPPED, Arg.count(filter.dropped)))
                // A launch that ended without a pid line leaves no record: release any delivery waiting for one.
                if (recordNeeded) FallbackLaunchWindow.close()
            }
        }.apply { isDaemon = true; name = "recorder-launch-drain-$attempt" }.start()

        // Return the moment the binder lands; otherwise wait out the keep-alive window (the launch
        // failed to come up and the caller's retry will reconnect + relaunch).
        val deadline = System.currentTimeMillis() + DRAIN_BUDGET_MS
        while (System.currentTimeMillis() < deadline) {
            if (RecorderConnection.isConnected) {
                SetupLog.d(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_BINDER_ARRIVED_DURING, Arg.seq(attempt)))
                return LaunchStep.ISSUED
            }
            runCatching { Thread.sleep(POLL_INTERVAL_MS) }
        }
        return LaunchStep.ISSUED
    }

    /** What [launchOnce] did. */
    private enum class LaunchStep { ISSUED, BINDER_ALREADY_HERE, SPARED_RECORDING_DAEMON }

    /**
     * Best-effort: kill any already-running [RecorderServer] daemon over the embedded ADB shell so a
     * fresh launch never has to coexist with an orphaned/stale one. See [KILL_STALE_CMD] for the
     * self-exclusion detail. The command is not backgrounded, so the shell EOFs when the scan finishes.
     */
    private fun killStaleDaemons(context: Context) {
        runShell(context, BoundedName.LAUNCHER_KILL, KILL_STALE_CMD)
    }

    /**
     * For the mode switch (W3-G05 r2, general M1): a built-in daemon whose `destroy()` did not answer is ended by pid, through the same
     * re-verified clear a launch uses (a daemon recording a session is spared). False = spared, nothing killed.
     */
    internal fun clearStaleDaemonsForSwitch(context: Context): Boolean = clearStaleDaemons(context)

    /**
     * Clears stale daemons before a launch, except one that is recording a session (see [StaleDaemonPolicy]). False
     * means a recording daemon was left alone and the caller must launch nothing.
     *
     * Owner decision (2026-11-22): this also spares a daemon from an OLD APK when an update lands during a call, however
     * long the call lasts: the app refuses that daemon's binder (STALE_APK, not a refusal that withdraws the spare), so
     * it is never "held", but while a call is up and its file grows it is left alone. It finishes that call; the next
     * launch after it ends replaces it as before.
     */
    private fun clearStaleDaemons(context: Context): Boolean = StaleDaemonClearing.clear(object : StaleDaemonClearing.Env {
        override fun staging(): StaleDaemonClearing.Staging = stagingFacts(context)
        override fun watchSpares(): StaleDaemonClearing.WatchSpares = watchSpareFacts(context)

        override fun inCall(): Boolean? = callUpByAudioMode(context, SetupTag.RECORDER_LAUNCHER)

        override fun probeOutput(): String? = runShell(
            context, BoundedName.LAUNCHER_SCAN, LIST_DAEMONS_CMD,
            stopWhen = { text -> text.lines().any { it.trim() == StaleDaemonPolicy.END_MARKER } },
            park = DebugFaults.current().has(DebugFaults.Fault.BRINGUP_PARK_SCAN),
        )
        override fun kill() = killStaleDaemons(context)
        override fun killHard(pids: List<Int>) { runShell(context, BoundedName.LAUNCHER_KILL, "kill -9 " + pids.filter { it > 1 }.joinToString(" ")) }
        override fun log(line: SafeLine) = SetupLog.i(SetupTag.RECORDER_LAUNCHER, line)
        override fun warn(line: SafeLine) = SetupLog.w(SetupTag.RECORDER_LAUNCHER, line)
        override fun spareAllowed(inCall: Boolean?) = SpareMemory.shared.stillAllowed(SystemClock.elapsedRealtime(), inCall)
        override fun orphanCallEnded(): Boolean = OrphanRecorderSession.sessionCallEnded(context)
        override fun noteSpared() = SpareMemory.shared.noteSpared(SystemClock.elapsedRealtime())
    })

    /**
     * Whether the staged session's file is being written (the evidence a daemon is mid-call), read for [StaleDaemonClearing]. Shared with
     * the Shizuku bring-up's spare check ([ShizukuSpareEnv], W3-G05 §14.3), so the two cannot drift.
     */
    internal fun stagingFacts(context: Context): StaleDaemonClearing.Staging {
        val path = OrphanRecorderSession.sessionStagingPath(context)
            ?: return StaleDaemonClearing.Staging(null, false, SafeLine.of(RecorderLines.RS_SDC_DETAIL_NO_SESSION))
        val file = java.io.File(path)
        if (!file.exists()) return StaleDaemonClearing.Staging(path, false, SafeLine.of(RecorderLines.RS_SDC_DETAIL_MISSING))
        val age = System.currentTimeMillis() - file.lastModified()
        val before = file.length()
        // Only when the modification time is old does a second read, a moment later, settle it.
        // A fresh write needs no second read, and neither does a record left over from an earlier call.
        val after = if (age in 0..StaleDaemonPolicy.FRESH_WRITE_MS || age > StaleDaemonPolicy.STALE_SESSION_MS) null else {
            runCatching { Thread.sleep(STAGING_REREAD_MS) }
            file.length()
        }
        return StaleDaemonClearing.Staging(
            path, StaleDaemonPolicy.isGrowing(age, before, after),
            SafeLine.of(
                RecorderLines.RS_SDC_DETAIL_AGE, Arg.ms(age), Arg.bytes(before),
                if (after == null) Arg.line(SafeLine.of(RecorderLines.RS_SDC_NA)) else Arg.bytes(after),
            ),
        )
    }

    /**
     * The call watch's spares on disk (review H3), for both clears (this launcher and [ShizukuSpareEnv]). Empty when the folder does not
     * exist (the switch was never on): no read, nothing changes.
     */
    internal fun watchSpareFacts(context: Context): StaleDaemonClearing.WatchSpares {
        val dir = com.baba.callvault.services.recording.callwatch.CallWatchSpares.dir(context)
        if (!dir.isDirectory) return StaleDaemonClearing.WatchSpares.NONE
        return com.baba.callvault.services.recording.callwatch.CallWatchDisk.watchSpares(dir, System.currentTimeMillis()) { f ->
            runCatching { Thread.sleep(STAGING_REREAD_MS) }
            f.length()
        }
    }

    /** Whether a call is up by the audio mode; null when it could not be read. Said under [tag]. Shared as above. */
    internal fun callUpByAudioMode(context: Context, tag: SetupTag): Boolean? = runCatching {
        val mode = (context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager).mode
        SetupLog.i(tag, SafeLine.of(SetupLines.LA_AUDIO_MODE, Arg.status(mode)))
        AfterCallPolicy.isCallAudioMode(mode)
    }.onFailure { SetupLog.w(tag, SafeLine.of(SetupLines.LA_AUDIO_MODE_FAILED, Arg.failure(it))) }.getOrNull()

    /**
     * Runs [command] over the embedded shell and returns what it printed, or null when nothing could be read. Bounded by
     * [LauncherShellRead] (N2-040): a read that parks is given up after [LauncherShellRead.CAP_MS] and its stream closed,
     * so it can no longer hold the heavy ADB lock. A cut-short scan lacks its end marker and so reads as unknown.
     */
    private fun runShell(context: Context, name: BoundedName, command: String, stopWhen: (String) -> Boolean = { false }, park: Boolean = false): String? =
        LauncherShellRead.read(
            name,
            open = { AdbShell.openShell(context, command) },
            input = { it.openInputStream() },
            stopWhen = stopWhen,
            park = park,
            log = { SetupLog.w(SetupTag.RECORDER_LAUNCHER, it) },
        )

    /**
     * Polls [RecorderConnection.isConnected] up to [waitMs]: CONNECTED as soon as it is. Waits for the binder. Stamps [LaunchProgress] once a second (a poll that is moving is progress) and when the binder arrives;
     * a call's stop ([BringUpDeadline]) ends it at the next poll (W3-G06 §2.6).
     */
    private fun pollConnected(waitMs: Long): Poll {
        val deadline = System.currentTimeMillis() + waitMs
        val stop = BringUpDeadline.current()
        var nextTick = System.currentTimeMillis() + POLL_PROGRESS_TICK_MS
        while (System.currentTimeMillis() < deadline) {
            if (RecorderConnection.isConnected) {
                LaunchProgress.stamp(ProgressStep.BINDER_ARRIVED)
                return Poll.CONNECTED
            }
            if (stop()) return Poll.STOPPED
            if (System.currentTimeMillis() >= nextTick) {
                LaunchProgress.stamp(ProgressStep.BINDER_POLL_TICK)
                nextTick += POLL_PROGRESS_TICK_MS
            }
            runCatching { Thread.sleep(POLL_INTERVAL_MS) }
        }
        return if (RecorderConnection.isConnected) Poll.CONNECTED else Poll.NONE
    }

    /** What a binder wait ended on (general M1): the binder, nothing within the wait, or the call's STOP (never read as "no binder"). */
    internal enum class Poll { CONNECTED, NONE, STOPPED }

    /**
     * General M1: the call's STOP ended this launch. One always-on line; no further attempt and no launch. A daemon launched a
     * moment ago may still deliver its binder, and is left to do so.
     */
    private fun stoppedByCall(context: Context, launch: LaunchContext, where: SafeLine): Boolean {
        launch.stoppedByCall = true
        launch.lastFailedStep = LaunchFailedStep.STOPPED
        timeline(context, SafeLine.of(SwitchLines.SW_L_STOPPED_BY_CALL, Arg.code(launch.caller), Arg.line(where)))
        return RecorderConnection.isConnected
    }

    /** One progress stamp per second of the binder poll (§2.6). */
    private const val POLL_PROGRESS_TICK_MS = 1_000L
}
