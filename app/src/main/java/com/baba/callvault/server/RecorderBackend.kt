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
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.system.diagnostics.MicOpDiagnostics
import com.baba.callvault.services.recording.DaemonKeepAliveService
import com.baba.callvault.services.recording.VoipCaptureController
import com.baba.callvault.utils.AppLogger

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

    private const val TAG = "CV:RecorderBackend"

    /** How long to wait for Shizuku to hand back a binder. Its bind is asynchronous. */
    private const val SHIZUKU_BIND_TIMEOUT_MS = 10_000L

    private const val POLL_MS = 100L

    /** Bound on each of the host calls made after a bring-up: the `ps` dump and the clear (G06-A, M8). */
    private const val STALE_CLEAR_CAP_MS = 2_000L

    /** How many stale hosts in a row one bind will retire before giving up. */
    private const val MAX_STALE_RETIREMENTS = 2

    /**
     * How long to wait for a torn-down recorder's binder to actually die before starting the next one.
     * Generous: getting this wrong reports the wrong backend as ready, which is worse than a slow switch.
     */
    private const val TEARDOWN_TIMEOUT_MS = 5_000L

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
    private val shizukuLock = ReentrantLock()

    private inline fun <T> underShizukuLock(what: String, otherwise: T, block: () -> T): T {
        if (!shizukuLock.tryLock(SHIZUKU_LOCK_WAIT_MS, TimeUnit.MILLISECONDS)) {
            AppLogger.w(TAG, "Gave up on $what: another recorder start was still running after ${SHIZUKU_LOCK_WAIT_MS}ms")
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

    /**
     * The last standalone run that COMPLETED (G06-A, review M5), or null in Shizuku mode. Written only by the run's own
     * leader, as its last step, so a run still in flight never changes what a caller of [recordingDaemonSpared] reads.
     */
    @Volatile
    private var lastCompletedRun: LaunchResult? = null

    /**
     * Asks the host to clear other recorder processes. Before it does, the always-on timeline gets the shell-user process
     * list with parents and start times, so a report shows what was there and who started it (BabApps #95). The dump is
     * one `ps` through the host, taken only here, once per bring-up.
     *
     * Both calls are bounded (G06-A, #214, r1 M8): a host that does not answer within [STALE_CLEAR_CAP_MS] cannot hold the
     * call's start. A call that did not answer is said as unknown, never as "nothing to clear".
     */
    private fun clearStaleRecorders(context: Context, caller: String, withProcessList: Boolean) {
        val service = RecorderConnection.service ?: return
        // Only after a real launch: an ensureRunning that found the recorder up must not add a `ps` to a call's start.
        val psLine = if (!withProcessList) null else {
            val ps = BoundedCall.run("cv-stale-ps", STALE_CLEAR_CAP_MS, log = { AppLogger.w(TAG, it) }) {
                service.diagnosticDump("processes_times", null)
            }
            StaleClearLine.unanswered(ps)?.let { "the process list did not come back ($it)" }
                ?: "before clearing leftovers, ${MicOpDiagnostics.recorderProcessLines((ps as BoundedResult.Done).value)}"
        }
        val said = listOfNotNull(psLine, clearLeftovers(service)).joinToString("; ")
        if (said.isNotEmpty()) runCatching { TransportTimeline.event(context, "recorder bring-up by $caller: $said") }
    }

    /**
     * The bounded "clear other recorder processes" call to [service], then the host's own count of what it did (the
     * [StaleRecorderScan.DUMP_KEY] dump). Returns the line to say, or null when there was nothing to clear.
     */
    private fun clearLeftovers(service: IRecorderService): String? {
        val r = BoundedCall.run("cv-stale-kill", STALE_CLEAR_CAP_MS, log = { AppLogger.w(TAG, it) }) {
            service.killStaleRecorders()
            service.diagnosticDump(StaleRecorderScan.DUMP_KEY, null).orEmpty()
        }
        return StaleClearLine.unanswered(r)?.let { "clearing other recorder processes did not answer ($it); unknown whether any were cleared" }
            ?: StaleClearLine.describe((r as BoundedResult.Done).value)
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
    fun recordingDaemonSpared(context: Context): Boolean =
        lastCompletedRun?.context?.sparedDaemon == true &&
            runCatching { BackendChoice.of(AppPreferences(context).getPrivilegedMode()) == BackendChoice.ADB }.getOrDefault(false)

    fun ensureRunning(context: Context, timeoutMs: Long = 24_000): Boolean {
        val prefs = AppPreferences(context)
        // STOPPED is the user's master switch off: no proactive path — app start, boot, the startup
        // warmup — may bring the recorder up. Observed on the OP9 (2026-10-11): after a Stop, the next
        // app launch cold-started the daemon here and even armed VoIP, undoing the teardown. A
        // Turning recording back on flips the pref to ACTIVE before RecordingSwitch.bringUp() reaches this, so
        // this never blocks the user turning recording back on.
        if (prefs.getRecordingState() == RecordingState.STOPPED) {
            AppLogger.i(TAG, "Recording is STOPPED by the user: not bringing the recorder up")
            return false
        }
        val mode = prefs.getPrivilegedMode()
        return when (BackendChoice.of(mode)) {
            BackendChoice.ADB -> {
                val caller = RecorderCaller.of(Throwable().stackTrace)
                // A background pairing probe (review C130) must not delay a call: cancel it and wait, bounded by its own short budget.
                if (!com.baba.callvault.services.recording.PairingProbeGate.shared.cancelAndAwait(com.baba.callvault.services.recording.PairingProbe.MAX_RUN_MS + 1_000L)) {
                    AppLogger.w(TAG, "a pairing probe did not finish within its bound; bringing the recorder up anyway")
                }
                // ONE bring-up at a time for every caller (BabApps #95): the launch and the clearing of leftovers that
                // follows it. A caller that arrives meanwhile waits for that run and shares its result, instead of
                // running its own "clear other recorder processes" against the host the first one just started.
                adbBringUp.run(
                    onJoin = { TransportTimeline.event(context, "recorder bring-up: $caller joined the one already running") },
                ) {
                    // This run's own context (G06-A): the launcher writes only here, so no other run can read or reset it.
                    val launch = LaunchContext(caller)
                    standaloneRun(context, launch, timeoutMs).also { lastCompletedRun = it }
                }.connected
            }
            BackendChoice.SHIZUKU -> {
                lastCompletedRun = null
                ensureShizukuRunning(context)
            }
        }
    }

    /** One standalone run, led by this thread: the launch, then the clearing of leftovers. */
    private fun standaloneRun(context: Context, launch: LaunchContext, timeoutMs: Long): LaunchResult {
        val caller = launch.caller
        val launched = RecorderServerLauncher.ensureServerRunning(context, launch, timeoutMs)
        // The launch can take many seconds. If the user moved to Shizuku meanwhile, this bring-up served the
        // mode they left: its cleanup below would kill the Shizuku recorder (C107).
        val stillStandalone = runCatching {
            BackendChoice.of(AppPreferences(context).getPrivilegedMode()) == BackendChoice.ADB
        }.getOrDefault(true)
        if (!stillStandalone) {
            launch.sparedDaemon = false
            AppLogger.w(TAG, "The mode changed to Shizuku while a standalone launch ran; its result is not used")
            TransportTimeline.event(context, "recorder bring-up by $caller: mode changed during the launch; its result is not used")
            return LaunchResult(false, launch)
        }
        // Symmetric with the Shizuku branch: our daemon clears any Shizuku-hosted recorder left
        // over from a previous mode. Shizuku's own removal cannot reach a service started by an
        // older app version (its args no longer match), so this is the only thing that can.
        if (launched) clearStaleRecorders(context, caller, withProcessList = launch.launchedThisRun)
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
     * @param evenIfRecording a mode switch is the user's own explicit act and always goes through; the
     *   post-update recovery is nobody's act and must never end a call in progress.
     * @param host the recorder to retire. Named by the caller, not re-read here: nothing serialises a
     *   caller against a bind callback, and a fresh binder that lands between a caller's diagnosis and
     *   this call must not be the one destroyed while the diagnosed one lives on.
     * @return false when the service was left alone because it is recording.
     */
    fun retireShizukuService(
        reason: String,
        timeoutMs: Long = TEARDOWN_TIMEOUT_MS,
        evenIfRecording: Boolean = false,
        host: IRecorderService? = RecorderConnection.service,
    ): Boolean =
        underShizukuLock("retiring the Shizuku recorder", otherwise = false) {
            retireShizukuServiceLocked(reason, timeoutMs, evenIfRecording, host)
        }

    private fun retireShizukuServiceLocked(
        reason: String,
        timeoutMs: Long,
        evenIfRecording: Boolean,
        host: IRecorderService?,
    ): Boolean {
        // Waited for the lock, and someone else already replaced this host: it is gone, and the binder
        // now held is the fresh one, which must not be torn down in its place.
        val current = RecorderConnection.service
        if (host != null && current?.asBinder() !== host.asBinder() &&
            !runCatching { host.asBinder().isBinderAlive }.getOrDefault(false)
        ) {
            AppLogger.i(TAG, "The recorder to retire is already gone and was replaced; keeping the current one")
            return true
        }
        // destroy() stops the recording and exits the process, and a daemon(true) service survives an
        // install — so it may be mid-call when the post-update recovery gets here. A stale host is a
        // problem for the NEXT call; ending this one to fix it trades a possible loss for a certain one.
        // An unanswered isRecording() counts as idle: a host that cannot answer is not one to protect.
        val isRecording = runCatching { host?.isRecording == true }.getOrDefault(false)
        if (isRecording && !evenIfRecording) {
            AppLogger.w(TAG, "Not retiring the Shizuku service: it is recording a call right now")
            return false
        }
        runCatching { host?.destroy() }
            .onFailure { AppLogger.d(TAG, "The user service did not answer destroy(): ${it.message}") }
        runCatching { ShizukuBackend.stop(remove = true) }
            .onFailure { AppLogger.w(TAG, "Could not stop the Shizuku service: ${it.message}") }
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
        underShizukuLock("checking the Shizuku recorder's APK", otherwise = false) {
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

        AppLogger.w(TAG, "The recorder is running from ${hostApkPath ?: "a build too old to say"}, not the installed APK")
        return retireShizukuService("it is running from an APK that was replaced", timeoutMs, host = service)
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
    private fun awaitTeardown(reason: String, timeoutMs: Long = TEARDOWN_TIMEOUT_MS) {
        val clearedBy = SystemClock.elapsedRealtime() + timeoutMs
        while (RecorderConnection.isConnected && SystemClock.elapsedRealtime() < clearedBy) {
            Thread.sleep(POLL_MS)
        }
        if (!RecorderConnection.isConnected) {
            AppLogger.i(TAG, "Previous recorder is gone")
            return
        }
        // Do NOT carry this binder forward. It belongs to the host we just tore down, and keeping it
        // is how the app ended up in standalone mode recording through a Shizuku service — reported as
        // "Ready — using CallVault", with handoff, VoIP arming and speaker attribution all silently
        // absent. Dropping it makes the next ensureRunning start the right backend, or fail honestly.
        AppLogger.w(TAG, "The previous recorder is still connected after ${timeoutMs}ms")
        RecorderConnection.forceClear(reason)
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
    fun syncDiagnostics(context: Context) {
        val wanted = runCatching { AppPreferences(context).isLoggingEnabled() }.getOrDefault(false)
        runCatching { RecorderConnection.service?.setDiagnosticsEnabled(wanted) }
            .onFailure { AppLogger.d(TAG, "Could not set diagnostics on the recorder host: ${it.message}") }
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
            .onFailure { AppLogger.d(TAG, "Could not clear the recorder host's diagnostics: ${it.message}") }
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
     *  1. [switchTo] — tear the old backend down, reconcile the settings, set the mode.
     *  2. [ensureRunning] — bring the new backend up and wait for its binder.
     *  3. **Restart the keep-alive** in standalone. It is stopped on the way into Shizuku mode, and
     *     nothing restarted it on the way back until the next cold start of the app — and it *hosts VoIP
     *     detection*, so leaving it down silently costs detection as well as the daemon watchdog.
     *  4. **Wait for VoIP arming**, when the user has VoIP recording on.
     *
     * @return what the dialog should say, judged on the state that is true once all of that is done.
     */
    fun completeSwitch(context: Context, to: PrivilegedMode): ModeSwitchResult {
        switchTo(context, to)
        val connected = ensureRunning(context)

        run {
            // Safe to call unconditionally: start() applies KeepAlivePolicy (it runs in every mode; in Shizuku
            // mode it is the process anchor and never touches our ADB), and starting one that is already running is a no-op.
            runCatching { DaemonKeepAliveService.start(context) }
                .onFailure { AppLogger.w(TAG, "Could not restart the keep-alive after the switch: ${it.message}") }
        }

        // Shizuku mode's Wi-Fi join watch belongs to that mode only (review N15).
        runCatching { com.baba.callvault.services.recording.WifiJoinWatch.sync(context) }
            .onFailure { AppLogger.w(TAG, "Could not sync the Wi-Fi join watch after the switch: ${it.message}") }

        val voipArmed = when {
            !connected -> false
            !AppPreferences(context).isVoipRecordingEnabled() -> true
            else -> runCatching { VoipCaptureController.sync(context) }
                .onFailure { AppLogger.w(TAG, "VoIP arming after the switch failed: ${it.message}") }
                .getOrDefault(false)
        }
        AppLogger.i(TAG, "Switch to $to complete: connected=$connected voipArmed=$voipArmed")
        // A recorder is up in the new mode, so a "cannot record" warning from the old one is now false — and
        // nothing else would clear it. Seen on the OP9: Shizuku died in Shizuku mode (warning correct), the
        // switch to standalone succeeded, and the Shizuku warning stayed up over a working recorder.
        if (connected) {
            runCatching { com.baba.callvault.system.health.SilentFailureNotifier.clearRecorderUnavailable(context) }
        }

        return ModeSwitchResult.of(to, connected, voipArmed, shizukuStatus(context))
    }

    /**
     * Moves to [to], stopping whatever the old mode had running first.
     *
     * The order is the point. Two shell-uid recorders would compete for the same audio input and the
     * loser is not predictable, so the old one is stopped and only then is the new one started.
     */
    fun switchTo(context: Context, to: PrivilegedMode) {
        val prefs = AppPreferences(context)
        val from = prefs.getPrivilegedMode()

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
        // Stopping it here (rather than after `setPrivilegedMode`, where it used to live) closes the
        // window entirely: there is nothing left to resurrect the daemon we are about to destroy.
        // In both directions now: in Shizuku mode the keep-alive hosts app-call detection, and the death
        // of the Shizuku service being retired would otherwise send it straight back to Shizuku.
        if (BackendChoice.toTearDown(from, to) != null) {
            runCatching { DaemonKeepAliveService.stop(context) }
                .onFailure { AppLogger.w(TAG, "Could not stop the keep-alive before teardown: ${it.message}") }
        }

        when (BackendChoice.toTearDown(from, to)) {
            BackendChoice.ADB -> {
                AppLogger.i(TAG, "Leaving standalone mode; stopping our daemon")
                runCatching { RecorderConnection.service?.destroy() }
                    .onFailure { AppLogger.w(TAG, "Could not stop the daemon: ${it.message}") }
                awaitTeardown("it belongs to $from, and we are switching to $to")
            }
            BackendChoice.SHIZUKU -> {
                AppLogger.i(TAG, "Leaving Shizuku mode; releasing the user service")
                retireShizukuService("it belongs to $from, and we are switching to $to", evenIfRecording = true)
            }
            null -> {
                AppLogger.d(TAG, "Mode unchanged ($to); leaving the running recorder alone")
                return
            }
        }

        prefs.setPrivilegedMode(to)
        // Who changed the mode and when, in the always-on setup journal (BabApps item 92: the reporter's log
        // showed Shizuku mode on 10-22 and standalone by 11-15, with nothing saying how it got there).
        AppLogger.i(
            com.baba.callvault.utils.SetupSnapshot.MODE_TAG,
            com.baba.callvault.utils.SetupSnapshot.modeChange(
                from.name, to.name, com.baba.callvault.utils.SetupSnapshot.triggerOf(Throwable().stackTrace)
            )
        )
        // A Wireless debugging switch CallVault itself turned on for the built-in mode is released now (BabApps #424), by the normal rules.
        if (from == PrivilegedMode.STANDALONE && to.needsShizuku) {
            runCatching { com.baba.callvault.integrations.adb.ModeChangeWdRelease.onEnteredShizukuMode(context) }
                .onFailure { AppLogger.w(TAG, "Could not release Wireless debugging after the switch: ${it.message}") }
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
                .onFailure { AppLogger.d(TAG, "No previous Shizuku service to drop: ${it.message}") }

            // Stopped a second time, deliberately. The stop that matters happens before the teardown
            // above, so nothing can resurrect the daemon mid-switch; this one catches a keep-alive that
            // started again in between (it only checks the mode in onStartCommand, so one already
            // running when the switch happens never notices on its own). Stopping is idempotent, and
            // the cost of missing it is a foreground service polling for a daemon that must not exist.
            runCatching { DaemonKeepAliveService.stop(context) }
                .onFailure { AppLogger.w(TAG, "Could not stop the keep-alive: ${it.message}") }
        }

        // Turn off what the new mode cannot honour, rather than leaving switches on that promise
        // something they cannot deliver. Two of them (resilient recording, VoIP) previously produced
        // silent EMPTY recordings when the mode could not deliver, which is the worst possible shape
        // for a call recorder to fail in.
        // Put back what a previous switch took away, now that this mode can honour it again. Only ever
        // switches WE turned off, so the round trip is lossless without ever enabling something the user
        // turned off themselves. Before this, trying Shizuku once and coming straight back left resilient
        // recording, VoIP and offline recording off for good, and nothing said so.
        val restored = prefs.restoreWhatModeCanDoAgain(to)
        if (restored.isNotEmpty()) {
            AppLogger.i(TAG, "Turned back on (supported again in $to): ${restored.joinToString()}")
        }

        val turnedOff = prefs.disableWhatModeCannotDo(to)
        if (turnedOff.isNotEmpty()) {
            AppLogger.i(TAG, "Turned off (unsupported in $to): ${turnedOff.joinToString()}")
        }
        // App calls switched by the reconcile take the ring listener's approval with them (review C19).
        com.baba.callvault.services.recording.VoipRingListenerAccess.syncIfAffected(context, restored + turnedOff)
        AppLogger.i(TAG, "Privileged mode is now $to")
    }

    /**
     * Whether the chosen mode can actually serve a recorder right now, without starting anything.
     *
     * What the status row on Settings reports. Standalone's readiness is a whole wizard's worth of
     * state and is reported elsewhere; this answers only the Shizuku half honestly.
     */
    fun shizukuStatus(context: Context): ShizukuStatus = ShizukuStatus.of(
        isRunning = ShizukuBackend.isRunning(),
        hasPermission = ShizukuBackend.hasPermission(),
        isInstalled = ShizukuBackend.isInstalled(context),
    )

    private fun ensureShizukuRunning(context: Context): Boolean =
        underShizukuLock("starting the Shizuku recorder", otherwise = false) { ensureShizukuRunningLocked(context) }

    private fun ensureShizukuRunningLocked(context: Context): Boolean {
        val installedApk = context.applicationInfo.sourceDir
        // retireIfStale also drops a holder whose binder is already dead, and answers "not stale" for it; so the
        // connection is asked again after it, or a call starting at that instant was told a recorder was up (C66).
        if (RecorderConnection.isConnected && !retireIfStale(installedApk) && RecorderConnection.isConnected) {
            AppLogger.d(TAG, "Recorder already connected; reusing existing binder")
            return true
        }

        val status = shizukuStatus(context)
        if (status != ShizukuStatus.READY) {
            AppLogger.i(TAG, "Shizuku cannot serve a recorder right now: $status")
            return false
        }

        if (!ShizukuBackend.start()) return false

        // The bind is asynchronous: Shizuku starts the process, then calls back. Poll the holder the
        // callback fills, exactly as the ADB path polls for its pushed binder.
        val deadline = SystemClock.elapsedRealtime() + SHIZUKU_BIND_TIMEOUT_MS
        var retirements = 0
        while (SystemClock.elapsedRealtime() < deadline) {
            // Asked BEFORE killStaleRecorders, which is the whole point: a stale host told to clear the
            // others kills the fresh one. Bounded, so a phone that keeps handing back a stale host ends
            // in an honest "no recorder" rather than in a loop.
            if (RecorderConnection.isConnected && retireIfStale(installedApk)) {
                if (++retirements > MAX_STALE_RETIREMENTS || !ShizukuBackend.start()) return false
                continue
            }
            if (RecorderConnection.isConnected) {
                // Our own detached ADB daemon survives the app and is not stopped by anything here —
                // so without this, both backends run and either may hold the binder the app talks to.
                // Measured on the OP9: an app in Shizuku mode recorded through the leftover daemon.
                // Always on (G06-A r2): the Shizuku host's clear result, like the standalone bring-up's.
                RecorderConnection.service?.let { clearLeftovers(it) }
                    ?.let { runCatching { TransportTimeline.event(context, "Shizuku recorder start: $it") } }
                return true
            }
            Thread.sleep(POLL_MS)
        }
        AppLogger.w(TAG, "Shizuku did not hand back a recorder binder within ${SHIZUKU_BIND_TIMEOUT_MS}ms")
        return false
    }
}
