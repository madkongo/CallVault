/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import android.app.Notification
import com.baba.callvault.system.health.MicPrivacy
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.diagnostics.RecorderLogMarkers
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.baba.callvault.R
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.DuringCallsWd
import com.baba.callvault.integrations.adb.DuringCallsWdPolicy
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.onboarding.SetupItemsOff
import com.baba.callvault.integrations.adb.ShutdownWdHook
import com.baba.callvault.integrations.adb.WdState
import com.baba.callvault.integrations.adb.WirelessDebuggingReading
import com.baba.callvault.integrations.adb.ShutdownWdReceiver
import com.baba.callvault.services.call.ForegroundStartGuard
import com.baba.callvault.data.RecordingState
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.WdOffVerdictLines
import com.baba.callvault.integrations.adb.AutoBlocker
import com.baba.callvault.integrations.adb.AutoBlockerNotice
import com.baba.callvault.integrations.adb.AdbdEarlyCheckPolicy
import com.baba.callvault.integrations.adb.AdbdEarlyCheckTrigger
import com.baba.callvault.integrations.adb.RecorderReach
import com.baba.callvault.integrations.adb.RecorderRingPing
import com.baba.callvault.integrations.adb.AdbdState
import com.baba.callvault.integrations.adb.DisarmTrigger
import com.baba.callvault.integrations.adb.OfflineRecording
import com.baba.callvault.integrations.adb.WifiLinkChangeTracker
import com.baba.callvault.integrations.adb.LinkChangeAttribution
import com.baba.callvault.integrations.adb.OffAttribution
import com.baba.callvault.integrations.adb.OffMoment
import com.baba.callvault.integrations.adb.ConnectPortFinder
import com.baba.callvault.integrations.adb.ConnectServiceBackoff
import com.baba.callvault.integrations.adb.WifiJoinFacts
import com.baba.callvault.integrations.adb.WifiJoinRecoveryPolicy
import com.baba.callvault.integrations.adb.UsbDebuggingRestorer
import com.baba.callvault.integrations.adb.ShellReadNeed
import com.baba.callvault.integrations.adb.UsbDebuggingShellRead
import com.baba.callvault.integrations.adb.OncePerDownPeriod
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.integrations.adb.WifiIdentity
import com.baba.callvault.integrations.adb.WirelessDebuggingSettledVerdict
import com.baba.callvault.integrations.adb.WirelessDebuggingOffCause
import com.baba.callvault.integrations.adb.DeveloperOptions
import com.baba.callvault.integrations.adb.UsbDefaultConfig
import com.baba.callvault.integrations.adb.UsbNotice
import com.baba.callvault.integrations.adb.WirelessDebuggingPolicy
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.ShizukuBind
import com.baba.callvault.server.ShizukuStatus
import com.baba.callvault.server.RecorderServerLauncher
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import com.baba.callvault.utils.safelog.templates.KeepAliveLines
import com.baba.callvault.utils.safelog.templates.WdLines
import com.baba.callvault.utils.safelog.templates.RescueLines
import com.baba.callvault.utils.safelog.templates.UiLines

/**
 * Persistent foreground service that keeps CallVault's privileged recorder daemon WARM — our
 * equivalent of what Shizuku's manager app does for its server: a durable foreground presence that
 * anchors the app process and actively re-warms the daemon the moment it dies, so a call is captured
 * instantly (over binder) instead of paying a cold-start that outlasts a short call.
 *
 * **Why a foreground service.** OnePlus/ColorOS reaps our detached shell-uid daemon on idle and on
 * screen transitions (it restarts adbd, which the daemon dies with). Holding a foreground service (a)
 * keeps our own process important, and (b) lets us notice the daemon died and relaunch it — ideally
 * BEFORE the next call. Recording itself flows over the daemon's binder, so once warm, calls record
 * even with Wi-Fi off (over the opt-in loopback transport).
 *
 * **Fast recovery.** A confirmed binder-death ([onDaemonDiedImmediate]) relaunches immediately, and the
 * notification flips to "ready" the instant the relaunch succeeds. A cheap 60s binder-liveness watchdog
 * is the backup for a death we somehow missed.
 *
 * **Modes.** Runs in every mode ([KeepAlivePolicy]). Standalone: the above, over our own ADB. Shizuku (app calls
 * on or off): the process anchor and status notice only; Shizuku keeps its own user service alive, and nothing
 * here touches our ADB (every ADB path is behind usesAdb(), re-read each time).
 */
class DaemonKeepAliveService : Service() {

    private val watchdogHandler = Handler(Looper.getMainLooper())
    /**
     * Null when it cannot be built. This service anchors carrier recording, so it must outlive its app-call detector:
     * on Android 11 the detector's constructor threw (2026-11-20), and the plain [VoipCallDetector.sync] below threw
     * again after the notification's guarded read, crash-looping the app on every start.
     */
    /** The always-on record of a part the keep-alive went on without; the once-per-process rule is [UnavailablePartLog]'s. */
    private fun recordUnavailablePart(line: SafeLine) = CallEndLog.record(applicationContext, line)

    private val voipDetector: VoipCallDetector? by lazy {
        voipDetectorFactoryForTest?.let { return@lazy it(applicationContext) }
        val what = "App-call detection"
        val alwaysOn: (Throwable) -> Unit = { failure ->
            UnavailablePartLog.recordOnce(what, failure, ::recordUnavailablePart)
        }
        buildOptionalPart(TAG, what, onFailure = alwaysOn) {
            VoipCallDetector(applicationContext).apply {
                // Reuse the permanent keep-alive notification to show that a VoIP call is being recorded,
                // rather than adding a second one. Without this the user has no sign it is working.
                onRecordingStateChanged = { updateNotification(RecorderConnection.isConnected) }
            }
        }
    }
    private var lastReady: Boolean? = null
    private val shellUsbReadGate = ShellUsbReadGate()

    /** G07-E (#368): the per-tick snapshot and USB read run here, not on a new raw thread each; stopped in onDestroy. */
    private val keepAliveIoThread = WdWatchThread("cv-keepalive-io")
    private val keepAliveIo = KeepAliveIo { keepAliveIoThread.post(it) }

    /** The heartbeat mark and the reboot retry, each on a worker of its own: a stalled USB read or snapshot must not hold them (G07-E r2). */
    private val markThread = WdWatchThread("cv-keepalive-mark")
    private val retryThread = WdWatchThread("cv-keepalive-retry")
    private val markIo = KeepAliveIo { markThread.post(it) }
    private val retryIo = KeepAliveIo { retryThread.post(it) }

    /** Whether the last notification built carried the "tap Allow" notice; only changes are journalled. */
    private var lastNoticeWasAllowPrompt = false

    /** Serialises and throttles relaunch attempts, and expires one that never came back. */
    private val rewarmGate = RewarmGate(stuckAfterMs = REWARM_STUCK_MS, throttleMs = REWARM_THROTTLE_MS)
    private val openPortFailures = OpenPortFailures()
    private val pairingProbe = PairingProbeSchedule()

    /**
     * Decides how to recover, and notices when recovery itself has stopped working.
     *
     * Process-wide rather than per-service-instance ([stuckRecovery]) so the failure streak survives the
     * service being restarted — the 2026-08-18 wedge outlived both an app restart and a reboot, and a
     * streak that resets on every restart would never reach the escalation it needs.
     */
    private val recoveryPolicy get() = stuckRecovery
    /** Consecutive "daemon down" readings — we only relaunch after a couple, to not churn on a blip. */
    private var downStreak = 0

    /** Set when BootReceiver started this service; the first watchdog tick uses and clears it (review C48). */
    private val bootStartTick = BootStartTick()

    /** Writes the transport-properties line once per period the recorder is down, whichever path sees it first. */
    private val downPeriodLogged = OncePerDownPeriod()

    private val watchdog = object : Runnable {
        override fun run() {
            reconcileAdbWatchers(WatchWhy.TICK)
            // One look at adbd per tick, so a running adbd clears a stopped streak and a real one accumulates (H1).
            if (usesAdb()) {
                runCatching { AdbShell.observeAdbd() }
                    .onFailure { AdbShell.logReadFailureOnce(applicationContext, "observeAdbd", it) }
            }
            // Consumed by EVERY tick, up or down: a flag left set by an up first tick would skip the debounce hours later.
            val firstTickAfterBoot = bootStartTick.consume()
            val alive = isDaemonAlive()
            // A recorder that went down without a binder-death signal (killed with its process group, or never
            // came up) used to leave no death line at all. Once per down period; the death path marks it too.
            // Only where the ADB transport is in use: in Shizuku mode the adbd props say nothing about why it is down.
            if (usesAdb() && downPeriodLogged.shouldWrite(down = !alive)) {
                runCatching { TransportTimeline.recorderDied(applicationContext, SafeLine.of(AdbLines.DEATH_LABEL_FIRST_SEEN)) }
                    .onFailure { AppLogger.w(TAG, "keep-alive: could not write the recorder-down line: ${it.message}") }
            }
            if (alive != (lastReady == true)) {
                lastReady = alive
                updateNotification(alive)
                AppLogger.d(TAG, "keep-alive: daemon alive=$alive")
                // The daemon has just come up, so the shell is free and nothing is racing us — the calm
                // moment to find out the USB mode if we never managed to. The recording path's own
                // attempt gets one un-retried shot while a call is starting, and on the device in issue
                // #22 that shot always failed, leaving the advice permanently unsayable.
                if (alive && usesAdb()) readUsbDefaultIfStillUnknown()
            } else if (!alive) {
                // Down and still down: what the notice should say can change without the daemon
                // changing — the failure streak trips, Wi-Fi drops or returns — so re-read it each tick
                // rather than leave "starting up" on screen for a recovery that cannot happen (#39).
                updateNotification(false)
            }
            // G08-A1: a Phone permission taken away (or given back) changes the ready notice without the recorder changing, so 4720 is rebuilt
            // on the change itself, not once a day: one cached read per tick, and a post only when the answer moved.
            refreshForPhonePermission(alive)
            if (alive) {
                downStreak = 0
                ShizukuDownDiagnosis.onRecorderUp()
                // A live daemon ends any failure streak, however it came back. The streak used to clear only
                // when OUR relaunch succeeded, so a recorder brought back by something else — a re-pair from
                // the "Pairing expired" card, or a call's own launch — left Home on "Recording is down" while
                // it recorded fine (OP9, 2026-09-29).
                recoveryPolicy.onAttemptSucceeded()
                shizukuRecovery.onAttemptSucceeded()
                refusalLatch.clear() // a live recorder ends any remembered refusal (audit #14)
            } else {
                // Debounce: act only after DOWN_STREAK_THRESHOLD consecutive down reads, so a transient
                // binder blip doesn't trigger a relaunch (which would kill+respawn a daemon that was fine).
                // The first tick of a boot-started keep-alive is already debounced (review C48): nothing ran before it.
                val afterBoot = firstTickAfterBoot
                downStreak = RewarmDecisions.downStreakAfterTick(downStreak, alive = false, firstTickAfterBoot = afterBoot)
                if (afterBoot) AppLogger.i(TAG, "keep-alive: first tick after a boot start finds the recorder down — relaunching without waiting a second tick")
                if (downStreak >= DOWN_STREAK_THRESHOLD) maybeRewarm()
                // Shizuku mode: one status read and the cause line, on the worker (§3.2); coalesced, never on main.
                if (!usesAdb()) downDiagnosisThread.handler()?.let { h -> h.removeCallbacks(shizukuDiagnosisWork); h.post(shizukuDiagnosisWork) }
            }
            // A boot alert held back for Wi-Fi (audit #13): due once the grace is over and the recorder is still down.
            runCatching {
                if (com.baba.callvault.services.boot.DeferredBootAlert.shared.dueOnTick(alive, SystemClock.elapsedRealtime())) {
                    AppLogger.i(TAG, "keep-alive: the recorder is still down after the boot grace; posting the held-back alert")
                    // Off main (the cause read, a binder post and its line). The worker is gone only while this service tears down:
                    // then the next keep-alive's R1 alert tells the user, and nothing is posted from main (G07-B r2, Kotlin L1).
                    val held = Runnable { SilentFailureNotifier.warnRecorderDownNow(applicationContext, DownSource.BOOT_HELD) }
                    if (!downDiagnosisThread.post(held)) {
                        // Stopping: nothing posted from main, and the alert is put back (owed at the next tick), never consumed.
                        com.baba.callvault.services.boot.DeferredBootAlert.shared.putBack(SystemClock.elapsedRealtime())
                        AppLogger.w(TAG, "keep-alive: stopping; the held-back boot alert is put back for the next tick")
                    }
                }
            }.onFailure { AppLogger.w(TAG, "Held-back boot alert check failed: ${it.message}") }
            runCatching { downAlert.onTick(alive) }
                .onFailure { AppLogger.w(TAG, "Recorder-down alert check failed: ${it.message}") }
            runCatching { autoBlockerTick(alive) }
                .onFailure { AppLogger.w(TAG, "Auto Blocker check failed: ${it.message}") }
            // G04-E (#124): the network check and the release after a call ride this tick (they run on their own worker; nothing here blocks).
            if (usesAdb()) DuringCallsWd.requestWork(applicationContext)
            if (alive) requestMicPrivacyCheck()
            // G05-D: Shizuku mode, the host pings: one bounded isRecording() round trip on the probe's worker, at most one in flight.
            probeShizukuHost(alive)
            if (alive && usesAdb()) syncShellUsbRead()
            if (usesAdb()) timelineSnapshot(alive, SnapshotWhy.TICK)
            // Another mode writes nothing: a pending marker only resolves (stale: ownership restored, switch left alone), on the timeline thread, never committing on main.
            else if (com.baba.callvault.integrations.adb.JoinToggleMarker(applicationContext).isPending()) timelineSnapshot(alive, SnapshotWhy.TICK, writeSnapshot = false)
            healSharedNotice()
            // A disarm that waited for a call (audit #15); a cheap flag read when nothing is pending. Looks for no call itself.
            OfflineRecording.runPendingDisarmAsync(applicationContext, DisarmTrigger.KEEP_ALIVE_TICK)
            // The recording folder, at most every few minutes and on its own thread (review C98): a folder deleted
            // between calls turns Home red and raises the alert before the next call, not after it.
            // Rides this existing tick (no timer of its own) and skips while a call is up (review 2026-11-20).
            com.baba.callvault.system.storage.RecordingFolderCheck.checkIfStale(
                this@DaemonKeepAliveService, SafeLine.of(RescueLines.FOLDER_TRIGGER_KEEP_ALIVE), com.baba.callvault.system.storage.FolderWatchPlan.KEEP_ALIVE_GOOD_MAX_AGE_MS,
            )
            // R5: once a day, whether the phone's own settings can stop calls being recorded (one combined notice).
            // Rides this existing tick; cheap between checks, and logs its own failures without throwing.
            com.baba.callvault.system.health.RecordingRiskNotice.evaluate(
                this@DaemonKeepAliveService, com.baba.callvault.system.health.RecordingRiskNotice.Trigger.TICK,
            )
            // #362: pushes the backup alarm on by ELAPSED time (no I/O here; at most once per 15 min, on the worker).
            KeepAliveBackupAlarm.onTick(applicationContext)
            // G04-D2 §2.3: a kept stale recorder (an install-over) is retried on this tick while none is held; no I/O here, it only posts.
            if (usesAdb()) com.baba.callvault.server.SideloadHandoverWiring.onKeepAliveTick(applicationContext, alive)
            watchdogHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    /**
     * Samsung Auto Blocker (BabApps #418), once a tick on the main looper: nothing here does I/O, it only asks the worker. The
     * worker clears the evidence a live recorder disproves, tells the user, and (recorder alive) asks the shell what the keys
     * read. While the recorder is down, decisions read the verdict themselves and only the key and the paired off stand the
     * relaunch down ([RewarmDecisions]).
     */
    private fun autoBlockerTick(alive: Boolean) {
        autoBlockerAliveAtTick = alive
        requestAutoBlockerCheck()
    }

    /**
     * The quick-settings Microphone access toggle (BabApps #409), read through the recorder's shell while idle. Its own owned
     * worker thread (stopped in onDestroy), coalesced like the Auto Blocker check; the main looper only asks. A change
     * rebuilds the notification so "Microphone access is off" appears (or goes) without waiting for something else to.
     */
    private val micPrivacyThread = WdWatchThread("cv-mic-privacy")

    /** G07-B: the recorder-down diagnosis (Shizuku status read and cause line, the held-back boot alert) runs here, never on main. */
    private val downDiagnosisThread = WdWatchThread("cv-down-diagnosis")
    private val shizukuDiagnosisWork = Runnable { runCatching { ShizukuDownDiagnosis.refresh(applicationContext) } }
    private val micPrivacyRequested = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun requestMicPrivacyCheck() {
        if (!micPrivacyRequested.compareAndSet(false, true)) return
        if (!micPrivacyThread.post(micPrivacyWork)) micPrivacyRequested.set(false)
    }

    private val micPrivacyWork = Runnable {
        micPrivacyRequested.set(false)
        try {
            // #396: the no-call look for a stray capture rides this same worker (throttled inside; it only says what it found).
            runCatching { MicOpAutoHeal.checkIdle(applicationContext) }
            // Idle only: a fresh enough reading is reused, and nothing is forked while a call runs (the call reads it itself).
            if (!MicPrivacy.isStale(MIC_IDLE_MAX_AGE_MS)) return@Runnable
            if (com.baba.callvault.system.updates.CallInProgressGate.isCallInProgress(applicationContext)) return@Runnable
            val before = MicPrivacy.isBlocked()
            MicPrivacy.refresh(applicationContext, "keep-alive tick")
            if (before != MicPrivacy.isBlocked()) watchdogHandler.post { if (!serviceDestroyed) updateNotification(isDaemonAlive()) }
        } catch (t: Throwable) {
            AppLogger.w(TAG, "Microphone toggle check failed: ${t.message}")
        }
    }

    @Volatile private var autoBlockerAliveAtTick = false
    private val autoBlockerKeyChanged = java.util.concurrent.atomic.AtomicBoolean(false)
    private val autoBlockerRequested = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The worker's own owned HandlerThread (started on first use, stopped in onDestroy), never the main looper. */
    private val autoBlockerThread = WdWatchThread("cv-auto-blocker")

    /** Its own worker for the Shizuku host probe (G05-D): a bounded binder call and, rarely, a retire that waits for a lock. Never main. */
    private val hostProbeThread = WdWatchThread("cv-host-probe")
    private val probeTick = com.baba.callvault.server.ShizukuProbeTick()

    /** Coalesced: any number of requests before the worker runs are one run. */
    private fun requestAutoBlockerCheck() {
        if (!autoBlockerRequested.compareAndSet(false, true)) return
        if (!autoBlockerThread.post(autoBlockerWork)) autoBlockerRequested.set(false)
    }

    private val autoBlockerWork = Runnable {
        autoBlockerRequested.set(false)
        try {
            val alive = autoBlockerAliveAtTick
            if (autoBlockerKeyChanged.getAndSet(false)) AutoBlocker.applyKeyChange(applicationContext)
            if (alive) AutoBlocker.noteRecorderAlive(applicationContext)
            if (!alive) observeShizukuAutoBlockerSignal()
            AutoBlockerNotice.evaluate(applicationContext)
            if (alive && usesAdb()) AutoBlocker.recordShellRead(applicationContext)
        } catch (e: Exception) {
            AppLogger.w(TAG, "Auto Blocker check failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** Shizuku mode: a server that is gone with both debugging switches off, on a phone with Samsung's Auto Blocker, is only said, never acted on. */
    private fun observeShizukuAutoBlockerSignal() {
        if (usesAdb()) return
        val answers = runCatching { com.baba.callvault.server.ShizukuBackend.probe().answers }.getOrDefault(true)
        AutoBlocker.observeShizukuSignal(
            applicationContext,
            shizukuServerAnswers = answers,
            wirelessDebuggingOff = WirelessDebuggingReading.state(applicationContext) == WdState.OFF,
            usbDebuggingOff = AdbShell.usbDebuggingState(applicationContext).isOff,
        )
    }

    /** The Auto Blocker key changed: what was inferred is stale; a down recorder may be tried again at once. Nothing but a flag and a request on main. */
    private val autoBlockerObserver = object : ContentObserver(watchdogHandler) {
        override fun onChange(selfChange: Boolean) {
            AutoBlocker.noteKeyEvent()
            autoBlockerKeyChanged.set(true)
            requestAutoBlockerCheck()
            if (!serviceDestroyed && !isDaemonAlive()) maybeRewarm(force = true)
        }
    }

    /** Raises and takes down the loud "Calls are not being recorded" alert (review R1); see [RecorderDownAlertRunner]. */
    private val downAlert = RecorderDownAlertRunner(
        // G04-E (#124): between calls "only during calls" keeps the recorder down on purpose, so the R1 alert has nothing to say (design §7.4).
        isSwitchedOff = {
            AppPreferences(applicationContext).getRecordingState() == RecordingState.STOPPED ||
                DuringCallsWd.relaunchVerdict(applicationContext, armWindow = false) == DuringCallsWdPolicy.Relaunch.STAND_DOWN
        },
        nowMs = { SystemClock.elapsedRealtime() },
        describeCause = {
            // The one diagnosis (§3.1): no sentence picked by mode; the mode is only logged.
            val notice = ReadinessNoticeText.current(this, ready = false)
            val reason = LocalizedContext.of(this).getString(ReadinessNoticeText.downTextNow(this, notice))
            RecorderDownAlertRunner.Cause(
                notice, reason,
                shizukuMode = runCatching { AppPreferences(applicationContext).getPrivilegedMode().needsShizuku }.getOrDefault(false),
            )
        },
        post = { reason -> SilentFailureNotifier.warnRecorderDown(applicationContext, reason) },
        clear = { SilentFailureNotifier.clearRecorderUnavailable(applicationContext) },
        alwaysOnLog = { line -> com.baba.callvault.integrations.adb.UsbDebuggingEvents.record(applicationContext, line) },
    )

    private val healSharedNoticeRunnable = Runnable { healSharedNotice() }

    /**
     * Puts "Ready" back when what is actually posted under the shared id is a leftover from a call.
     *
     * A service's notification is posted asynchronously by system_server, while "Ready" goes straight to
     * NotificationManager — so a recording post can land after "Ready" and sit in the shade with nothing to
     * replace it: "Recording in progress" 30 s after the call, on a LAVA LXX508 (2026-09-26). This reads the
     * posted notification rather than trusting the order things were sent in. Runs a moment after each
     * release and on every watchdog tick.
     */
    private fun healSharedNotice() {
        val posted = runCatching {
            getSystemService(NotificationManager::class.java).activeNotifications
                .firstOrNull { it.id == NOTIF_ID }?.notification?.channelId
        }.getOrNull()
        if (!SharedStatusNotice.isStale(posted, CHANNEL_ID)) return
        AppLogger.i(TAG, "A leftover call notification ($posted) was still up after the call; putting \"Ready\" back")
        repostAsForeground(isDaemonAlive())
    }

    /**
     * Puts "Ready" back through this service's own startForeground rather than NotificationManager.notify.
     *
     * On a Pixel 10 Pro XL (Android 17, #73) notify() on the shared id did nothing: the heal ran twice and the
     * finished call's notification stayed until the user swiped it. startForeground updates the notification
     * this foreground service holds, which is the slot the leftover sits in. Only this heal uses it, so phones
     * where notify() works (the OP9, Android 14: three calls, never stale) never take this path.
     */
    private fun repostAsForeground(ready: Boolean) {
        if (ready) runCatching { SilentFailureNotifier.clearRecorderUnavailable(applicationContext) }
        if (SharedStatusNotice.isHeldByRecording) return
        ensureOwnChannel()
        runCatching {
            startForeground(NOTIF_ID, buildNotification(ready), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            logNoticePost("re-posted through startForeground")
        }.onFailure {
            AppLogger.w(TAG, "Could not re-post \"Ready\" as the foreground notice (${it.message}); trying notify")
            updateNotification(ready)
        }
    }

    /**
     * Re-posts the notice of a recorded call that still holds the shared id, after another one released it.
     * Through this service's startForeground for the same reason as [repostAsForeground] (Q49: on Android 17 a
     * notify() on a foreground service's id does not replace what is shown).
     */
    private fun repostHeldAsForeground(held: Notification) {
        // Never hand startForeground a notice on a missing channel (review N22): it crashes the app later.
        if (ForegroundNoticeChannel.postAsForeground(applicationContext, held, ::startOwnForeground)) return
        AppLogger.w(TAG, "Could not re-post the remaining recording notice as the foreground notice; trying notify")
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, held) }
            .onFailure { e -> AppLogger.w(TAG, "Could not re-post the remaining recording notice: ${e.message}") }
    }

    /** The VoIP notice's Stop, Pause and Resume: what each does once the lock rule has let it through. */
    private fun handleVoipButton(action: String) {
        when (action) {
            ACTION_VOIP_STOP -> {
                AppLogger.i(TAG, "Stop pressed on the VoIP recording notification")
                VoipRecordingCoordinator.onCallEnded(applicationContext)
            }
            ACTION_VOIP_PAUSE, ACTION_VOIP_RESUME -> VoipRecordingCoordinator.setPaused(applicationContext, action == ACTION_VOIP_PAUSE)
        }
    }

    /**
     * The second fence for the app-call notice's buttons on API 30 (W3-G13 §2.1, §16.4; N2-027); see
     * [RecordingForegroundService]'s twin. A held tap applies on a positive unlocked read after one settle, else is refused and
     * the held notice is put back. Returns true when the command was held back. The `isDeviceLocked` read is one binder call on
     * the main thread, API 30 only, for a notification tap only: the one accepted exception to checklist Q8.
     */
    private fun heldByLockFence(intent: Intent): Boolean {
        val action = intent.action ?: return false
        val verdict = LockedActionFence.judge(
            android.os.Build.VERSION.SDK_INT, action,
            intent.getBooleanExtra(LockScreenActions.EXTRA_FROM_NOTIFICATION, false),
            intent.getBooleanExtra(LockScreenActions.EXTRA_VIA_UNLOCK, false),
        ) { LockState.read(this) }
        if (verdict == LockedActionFence.Verdict.APPLY) return false
        val kind = LockScreenActions.kindOf(action) ?: return false
        LockedActionSettle(this).settle({ LockState.read(this) }) { unlocked ->
            if (unlocked) {
                AppLogger.i(TAG, SafeLine.of(UiLines.LOCK_FENCE_SETTLED, Arg.code(kind)).render())
                handleVoipButton(action)
            } else {
                AppLogger.w(TAG, SafeLine.of(UiLines.LOCK_FENCE_REFUSED, Arg.code(kind)).render())
                val held = SharedStatusNotice.heldNotification
                if (held != null) repostHeldAsForeground(held)
            }
        }
        return true
    }

    /** startForeground under the shared id, for a notice [ForegroundNoticeChannel] has checked. */
    private fun startOwnForeground(notification: Notification) {
        startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    /**
     * Creates the keep-alive's channel, or re-states it: idempotent, and it keeps whatever the user set on it. Run
     * again before each foreground post of "Ready", since this service lives for days and a channel can be deleted
     * meanwhile; a foreground notice on a missing channel crashes the app (review N22).
     */
    private fun ensureOwnChannel() {
        runCatching {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.notif_readiness_channel), NotificationManager.IMPORTANCE_MIN).apply {
                    setShowBadge(false)
                    enableVibration(false)
                    setSound(null, null)
                },
            )
        }.onFailure { AppLogger.e(TAG, "Could not create the keep-alive notification channel: ${it.javaClass.simpleName}: ${it.message}") }
    }

    /**
     * True only if the daemon process actually answers a binder ping — more reliable than
     * [RecorderConnection.isConnected] (`service != null`), which can stay stale-true if linkToDeath
     * missed, or read false on a transient. Matches the recording liveness watch's probe.
     */
    private fun isDaemonAlive(): Boolean = runCatching {
        RecorderConnection.service?.asBinder()?.pingBinder() == true
    }.getOrDefault(false)

    /**
     * Watches "USB debugging" so the daemon never silently loses its last way in.
     *
     * `adbd` only runs while USB debugging or Wireless debugging is enabled. When USB debugging is on,
     * CallVault switches Wireless debugging off — correctly, since `adbd` stays up. But if the user then
     * turns USB debugging off, BOTH are off: `adbd` stops, the daemon dies with it, and nothing notices
     * until a call is missed. That is not hypothetical — it cost a real outgoing call, where the cold
     * start took 18.3 s against a 15 s call and the recording never began. Shizuku's own wiki describes
     * users doing exactly this, because some banking apps demand USB debugging be off.
     *
     * So the policy is re-evaluated when the switches change, not only when the daemon launches.
     */
    private val usbDebuggingObserver = object : ContentObserver(watchdogHandler) {
        override fun onChange(selfChange: Boolean) {
            if (!usesAdb()) return // Shizuku mode: the switches are not ours to act on
            // adbd may just have come up: a listener a hop left open is closed now, not at the next tick (round 5; one marker read on IO, nothing when none).
            com.baba.callvault.integrations.adb.DuringCallsWd.requestPairingClose(applicationContext, com.baba.callvault.integrations.adb.PairingRefreshRunner.CloseTrigger.SWITCH_CHANGED)
            // Tri-state on purpose: a build that redacts the setting reports every change as "off", and
            // treating that as the user's doing wipes the observation window and manufactures an
            // unrecordable window that never existed. Only a proven off counts as off.
            // The recorder's read describes the switch as it was; drop it and read again in the background.
            UsbDebuggingShellRead.forget()
            // Can change the answer (adbd restarts with the switch): a backed-off relaunch loop starts over (item 143).
            endBackoff(BackoffEnd.USB_SWITCH_CHANGED)
            refreshShellUsbRead()
            TransportTimeline.event(applicationContext, SafeLine.of(KeepAliveLines.TL_USB_SWITCH_CHANGED))
            val usb = AdbShell.usbDebuggingState(applicationContext)
            val wdOn = AdbShell.isWirelessDebuggingEnabled(applicationContext)
            // Both debugging switches forced off together right after our switch-on is Samsung Auto Blocker's signature (BabApps #418).
            // Counted only if both READ off now: our own write's event reads on, and is ignored.
            if (AutoBlocker.noteSwitchEvent(isUsb = true, ownOnWriteRecent = AdbShell.didWeJustSetWirelessDebugging(enabled = true), thisReadsOff = usb.isOff, otherReadsOff = !wdOn && !WirelessDebuggingReading.mayBeRedacted(applicationContext))) requestAutoBlockerCheck()
            // The notice names these switches, so it has to follow them immediately.
            updateNotification(isDaemonAlive())

            // The setting has just gone to 0 but adbd has not stopped yet, so the state still reads on — measured on
            // the OP9 (2026-11-04): this observer then did nothing at all. Look again once adbd has had time to stop.
            if (!usb.isOff && rawUsbDebuggingOff()) {
                Thread {
                    if (waitForUsbDebuggingOff()) watchdogHandler.post { onUsbDebuggingProvenOff() }
                }.apply { isDaemon = true; name = "cv-usb-off-settle" }.start()
                return
            }

            // Both directions matter, and both are immediate. Waiting for the next daemon launch to
            // re-evaluate means the user flips a switch and nothing visibly happens, which reads as
            // broken even when it eventually corrects itself.
            val reason = when {
                // USB debugging just went off. Stock Android stops adbd on that change whatever Wireless
                // debugging reads (init.usb.configfs.rc: sys.usb.config=none → stop adbd), and the daemon
                // dies with it. This is a user-caused unrecordable window opening RIGHT NOW, so the
                // observation window restarts immediately.
                usb.isOff -> return onUsbDebuggingProvenOff()
                // USB debugging now holds adbd up, so Wireless debugging is no longer needed. Dropping
                // it here is safe: with USB debugging enabled, toggling Wireless debugging does not
                // restart adbd (measured — its pid is unchanged), so the daemon is never at risk.
                wdOn -> "USB debugging switched on — Wireless debugging is no longer needed"
                else -> return
            }

            AppLogger.i(TAG, reason)
            applyTransportChange(usbOff = false)
        }
    }

    /**
     * USB debugging is proven off: stock Android stops adbd on that change whatever Wireless debugging reads
     * (init.usb.configfs.rc: sys.usb.config=none → stop adbd), and the daemon dies with it — an unrecordable
     * window opening right now, so the observation window restarts immediately.
     */
    private fun onUsbDebuggingProvenOff() {
        // BabApps #497: a proven off ends any claim that the switch was ours to turn off.
        runCatching { com.baba.callvault.integrations.adb.UsbOnOwnerStore(applicationContext).clear() }
        // In "only during calls" adbd is meant to be down between calls: the user's off opens no unrecordable window, and nothing is restored,
        // revived or relaunched for it. During a call (or when the call state cannot be read) the ordinary reaction stays.
        val reaction = com.baba.callvault.integrations.adb.UsbOffReaction.decide(
            duringCallsMode = com.baba.callvault.integrations.adb.DuringCallsWd.isActive(applicationContext),
            callUp = com.baba.callvault.integrations.adb.DuringCallsWd.callUpNow(applicationContext),
        )
        if (reaction == com.baba.callvault.integrations.adb.UsbOffReaction.Reaction.LEAVE_ALONE_IN_MODE) {
            AppLogger.i(TAG, "USB debugging switched off in 'only during calls': left alone between calls")
            updateNotification(isDaemonAlive())
            return
        }
        restartObservationWindow("USB debugging switched off")
        AppLogger.i(TAG, "USB debugging switched off — adbd stops with it; restarting it once the USB change settles")
        updateNotification(isDaemonAlive())
        applyTransportChange(usbOff = true)
    }

    private fun applyTransportChange(usbOff: Boolean) {
        Thread {
            runCatching {
                // Some phones switch USB debugging off by themselves (Honor's charge-only rule, Samsung).
                // Switching it back on is the only recovery that works away from Wi-Fi; the policy only does
                // it when the user cannot have done it by hand. See [UsbDebuggingRestorer].
                val restored = usbOff &&
                    UsbDebuggingRestorer.onUsbDebuggingOff(applicationContext, needsAdb = usesAdb())
                if (usbOff && !restored && usesAdb()) {
                    // The revival waits for the USB change to settle itself before touching Wireless
                    // debugging — a second wait here made recovery take 10.5 s on the OP9 instead of ~7.
                    AdbShell.reviveAdbdIfStopped(applicationContext, "USB debugging switched off", mayEnable = usesAdb())
                }
                // Re-runs the transport policy: with the daemon already connected this is just the
                // decision, no relaunch — and it is what switches Wireless debugging off.
                RecorderBackend.ensureRunning(applicationContext)
            }.onFailure { AppLogger.w(TAG, "Could not apply the transport change: ${it.message}") }
        }.apply { isDaemon = true; name = "cv-transport-change" }.start()
    }

    /** The raw setting reads 0. On a build that redacts it this is always true, so it only ever starts a look. */
    private fun rawUsbDebuggingOff(): Boolean =
        runCatching { Settings.Global.getInt(contentResolver, "adb_enabled", 1) == 0 }.getOrDefault(false)

    /** Waits up to [USB_OFF_SETTLE_MS] for USB debugging to be proven off (adbd stopped). Background thread only. */
    private fun waitForUsbDebuggingOff(): Boolean {
        val deadline = System.currentTimeMillis() + USB_OFF_SETTLE_MS
        while (System.currentTimeMillis() < deadline) {
            if (!rawUsbDebuggingOff()) return false
            if (AdbShell.usbDebuggingState(applicationContext).isOff) return true
            Thread.sleep(USB_OFF_POLL_MS)
        }
        return false
    }

    /**
     * Restarts the setup-health observation window the INSTANT readiness is lost, instead of waiting
     * for the user to next open the app ([com.baba.callvault.ui.viewmodels.HomeViewModel.refresh] is
     * otherwise the only place this window moves). Without this, a user who disables Wireless
     * debugging, misses a call, then re-enables it WITHOUT opening CallVault would never have the
     * unrecordable window recorded — and the missed call would read as a silent daemon failure
     * instead of a call that was never recordable in the first place.
     *
     * Wrapped so a failure here can never destabilise this service — health bookkeeping is strictly
     * secondary to keeping the daemon warm.
     */
    /**
     * Re-reads USB debugging through the recorder, off the main thread, and redraws the notice if the answer changed —
     * the only way to know it is off while Wireless debugging is also on (see [UsbDebuggingShellRead]).
     */
    private fun refreshShellUsbRead() {
        keepAliveIo.usbRead("always") { readShellUsb() }
    }

    /**
     * The keep-alive tick's (and a Wireless debugging change's) version of [refreshShellUsbRead]: asks the recorder only
     * where nothing cheaper answers ([ShellReadNeed.READ]); where R1 answers it records that proof instead, with a shell
     * read's freshness. G07-E: a tick reads only when the last try is 10 minutes old; an event ([force]) reads at once.
     */
    private fun syncShellUsbRead(force: Boolean = false) {
        keepAliveIo.usbRead(if (force) "event" else "tick") {
            val startedIn = UsbDebuggingShellRead.generation()
            val step = shellUsbReadGate.decide(AdbShell.usbDebuggingShellReadNeed(applicationContext))
            step.log?.let { AppLogger.i(TAG, it) }
            when (step.need) {
                ShellReadNeed.READ -> if (force || step.becameRead || UsbDebuggingShellRead.dueForRead()) readShellUsb()
                ShellReadNeed.R1_DECIDES -> UsbDebuggingShellRead.noteProvenOnByR1(startedIn)
                ShellReadNeed.SETTING_DECIDES -> UsbDebuggingShellRead.markNotNeeded()
            }
        }
    }

    /** Blocking: one read through the recorder; redraws the notice when the answer changed. */
    private fun readShellUsb() {
        val before = UsbDebuggingShellRead.current()
        val now = UsbDebuggingShellRead.refresh()
        if (now != null && now != before) {
            AppLogger.i(TAG, "USB debugging as the recorder reads it: ${if (now) "on" else "off"}")
            postToMain { updateNotification(isDaemonAlive()) }
        }
    }

    /**
     * One line of the always-on timeline, off the main thread (it reads several settings). On the keep-alive's one worker: the snapshot is
     * coalesced per word; the heartbeat mark and the reboot decision's retry are latest-wins on their own workers.
     */
    private fun timelineSnapshot(alive: Boolean, why: SnapshotWhy, writeSnapshot: Boolean = true) {
        keepAliveIo.snapshot("${why.word}/$alive/$writeSnapshot") {
            if (writeSnapshot) runCatching { TransportTimeline.snapshot(applicationContext, alive, SafeLine.of(why.word)) }
            // Rides this worker: a pending join-toggle marker is retried at every tick (item 143).
            if (why == SnapshotWhy.TICK) runCatching { recoverInterruptedToggle(RecoverWhy.TICK) }
        }
        if (why != SnapshotWhy.TICK || !watchersForAdb) return
        // The watch of the switch is alive (a throttled mark): what a reboot with no shutdown record is judged against (BabApps #434).
        markIo.latest("mark") { runCatching { WirelessDebuggingReading.noteWatchAlive(applicationContext) } }
        // A reboot decision waiting for the recorder's records tries again (cheap: nothing runs unless it is waiting).
        retryIo.latest("retry") {
            if (com.baba.callvault.integrations.adb.WdWaiting.isWaiting(applicationContext)) {
                runCatching { ShutdownWdHook.retryWaiting(applicationContext, WirelessDebuggingReading.stateWithRetry(applicationContext, attempts = 1, pauseMs = 0)) }
            }
        }
    }

    /** A relaunch not attempted, written once per reason in a row so a long outage is one line, not hundreds. */
    @Volatile private var lastSkip: SkipReason? = null
    private fun timelineSkip(reason: SkipReason) {
        if (reason == lastSkip) return
        lastSkip = reason
        TransportTimeline.event(applicationContext, SafeLine.of(KeepAliveLines.TL_NOT_RELAUNCHING, Arg.line(reason.line())))
    }

    /** The words of the three actions the screen receiver registers for; anything else reads `screen`, as a missing action always did. */
    private fun screenActionWord(action: String?): KeepAliveLines = when (action) {
        android.content.Intent.ACTION_SCREEN_ON -> KeepAliveLines.TL_SCREEN_ON
        android.content.Intent.ACTION_SCREEN_OFF -> KeepAliveLines.TL_SCREEN_OFF
        android.content.Intent.ACTION_USER_PRESENT -> KeepAliveLines.TL_USER_PRESENT
        else -> KeepAliveLines.TL_SCREEN
    }

    /** Screen and lock changes go on the timeline: the screen-off adbd restart is the suspect on these phones. */
    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            if (!usesAdb()) return
            if (intent.action == android.content.Intent.ACTION_SCREEN_ON || intent.action == android.content.Intent.ACTION_SCREEN_OFF) {
                lastScreenChangeAtMs = SystemClock.elapsedRealtime()
            }
            if (intent.action == ACTION_USB_STATE) {
                // Plugging or unplugging, or a USB mode change, is when adbd gets stopped (init.usb.configfs.rc); look at once (audit #4).
                requestEarlyAdbdCheck(AdbdEarlyCheckTrigger.USB_STATE_CHANGED)
                syncShellUsbRead(force = true) // an event: the recorder is asked at once, not at the next due tick (G07-E)
                return
            }
            TransportTimeline.event(applicationContext, SafeLine.of(screenActionWord(intent.action)))
            timelineSnapshot(isDaemonAlive(), SnapshotWhy.SCREEN)
            if (intent.action == android.content.Intent.ACTION_SCREEN_ON) {
                requestEarlyAdbdCheck(AdbdEarlyCheckTrigger.SCREEN_ON)
                syncShellUsbRead(force = true) // an event: the recorder is asked at once, not at the next due tick (G07-E)
                MicOpAutoHeal.onWayBackMayHaveAppeared(applicationContext, MicOpHealPolicy.Trigger.SCREEN_ON)
                pairingProbe.nudge() // brings a lost-pairing probe forward (review C130); the next tick may run it
                // A listener the pairing refresh could not close is tried again now (a stood-down pass at most every 5 min; one preference read otherwise).
                com.baba.callvault.integrations.adb.DuringCallsWd.requestPairingClose(applicationContext, com.baba.callvault.integrations.adb.PairingRefreshRunner.CloseTrigger.SCREEN_ON)
            }
        }
    }

    /** Screen off or device locked right now; an unreadable state counts as "someone may be there" (false). */
    private fun isScreenOffOrLocked(): Boolean {
        val interactive = runCatching { getSystemService(android.os.PowerManager::class.java)?.isInteractive }.getOrNull()
        val locked = runCatching { getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked }.getOrNull()
        return interactive == false || locked == true
    }

    /**
     * True when the screen is OFF (the user cannot be tapping), false when it is on and unlocked, null when it cannot be told. An awake LOCKED screen is null too:
     * the Quick Settings tile may toggle from the lock-screen shade, so "locked" is not proof that the user is away. An unreadable screen is never "on and unlocked".
     */
    private fun screenAsleepKnown(): Boolean? {
        val interactive = runCatching { getSystemService(android.os.PowerManager::class.java)?.isInteractive }.getOrNull()
        val locked = runCatching { getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked }.getOrNull()
        return when {
            interactive == false -> true
            interactive == null || locked == null || locked == true -> null
            else -> false
        }
    }

    private fun restartObservationWindow(reason: String) {
        runCatching {
            SetupHealthStore(applicationContext).observationWindowStart(isReady = false, System.currentTimeMillis())
        }.onFailure { AppLogger.w(TAG, "Could not restart the observation window ($reason): ${it.message}") }
    }

    /**
     * Notes who owns the Wireless debugging switch, and does nothing else.
     *
     * This used to switch it back **off** when the user turned it on while USB debugging was already
     * holding `adbd` up — redundant from CallVault's point of view, and reported by mirror176 in #30 as
     * the app taking away a switch he had flipped to reach his phone from a PC. It flicked off within a
     * second, and the note explaining why told him to disable USB debugging instead, which costs him
     * the thing he wanted. "Wireless debugging only while it is needed" is a rule about CallVault's own
     * use of the switch; it was being applied to the switch itself.
     *
     * So the reaction is gone and the bookkeeping stays: a change we did not make means the switch is
     * now the user's, and [AdbShell.releaseWirelessDebugging] will leave it alone.
     * [AdbShell.didWeJustSetWirelessDebugging] is what tells our own writes from theirs.
     */
    private val wirelessDebuggingObserver = object : ContentObserver(watchdogHandler) {
        override fun onChange(selfChange: Boolean) {
            if (!usesAdb()) return // Shizuku mode: the switches are not ours to act on
            com.baba.callvault.integrations.adb.DuringCallsWd.requestPairingClose(applicationContext, com.baba.callvault.integrations.adb.PairingRefreshRunner.CloseTrigger.SWITCH_CHANGED)
            // The shell read and the commits below must not run on the main looper: handled on the watch thread (BabApps #407).
            wdChangeHandler.noteArrival()
            wdWatch.post(wdChangeWork)
        }
    }

    private val wdChangeWork = Runnable { handleWirelessDebuggingChange() }

    private val wdWatch = WdWatchThread()

    /** Set in onDestroy: nothing posted to the main looper from the watch thread acts on a service that is gone. */
    @Volatile private var serviceDestroyed = false

    /** A main-looper post from the watch thread that does nothing once the service is destroyed. */
    private fun postToMain(work: () -> Unit) {
        watchdogHandler.post { if (!serviceDestroyed) work() }
    }

    private val wdChangeHost = object : WdChangeHost {
        override val applicationContext: Context get() = this@DaemonKeepAliveService.applicationContext
        override val wdWatch: WdWatchThread get() = this@DaemonKeepAliveService.wdWatch
        override val linkChanges get() = this@DaemonKeepAliveService.linkChanges
        override val refusalLatch get() = this@DaemonKeepAliveService.refusalLatch
        override var lastSeenWirelessDebuggingOn: Boolean?
            get() = this@DaemonKeepAliveService.lastSeenWirelessDebuggingOn
            set(value) { this@DaemonKeepAliveService.lastSeenWirelessDebuggingOn = value }
        override var lastWirelessDebuggingOnAtMs: Long
            get() = this@DaemonKeepAliveService.lastWirelessDebuggingOnAtMs
            set(value) { this@DaemonKeepAliveService.lastWirelessDebuggingOnAtMs = value }
        override val lastWifiLostAtMs: Long get() = this@DaemonKeepAliveService.lastWifiLostAtMs
        override fun usesAdb() = this@DaemonKeepAliveService.usesAdb()
        override fun endBackoff(why: BackoffEnd) = this@DaemonKeepAliveService.endBackoff(why)
        override fun syncShellUsbRead() = this@DaemonKeepAliveService.syncShellUsbRead(force = true)
        override fun postToMain(work: () -> Unit) = this@DaemonKeepAliveService.postToMain(work)
        override fun updateNotification(ready: Boolean) = this@DaemonKeepAliveService.updateNotification(ready)
        override fun isDaemonAlive() = this@DaemonKeepAliveService.isDaemonAlive()
        override fun maybeRewarm(force: Boolean) = this@DaemonKeepAliveService.maybeRewarm(force)
        override fun requestAutoBlockerCheck() = this@DaemonKeepAliveService.requestAutoBlockerCheck()
        override fun isScreenOffOrLocked() = this@DaemonKeepAliveService.isScreenOffOrLocked()
        override fun screenAsleepKnown() = this@DaemonKeepAliveService.screenAsleepKnown()
        override fun wifiLostRecently() = this@DaemonKeepAliveService.wifiLostRecently()
    }

    /** The settle step and the change handler live in WdOffSettler.kt and WdChangeHandler.kt. */
    private val wdOffSettler = WdOffSettler(wdChangeHost)
    private val wdChangeHandler = WdChangeHandler(wdChangeHost, wdOffSettler)

    /** Runs on the watch thread, never the main looper: it reads through the shell, commits and may wait. */
    private fun handleWirelessDebuggingChange() = wdChangeHandler.handle()

    /**
     * Approves each Wi-Fi the phone joins, while the recorder is alive to do it (opt-in, built-in mode).
     *
     * Android switches Wireless debugging off when Wi-Fi changes, and on a network it does not trust it asks
     * "Allow wireless debugging on this network?" the next time it is switched on. That next time is usually a
     * restart of the recorder, when no shell-uid process is left to approve it. See
     * [AdbShell.approveCurrentNetworkIfWanted].
     */
    private val wifiJoinCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) {
            lastWifiLostAtMs = SystemClock.elapsedRealtime()
            linkChanges.note(lastWifiLostAtMs, "onLost")
            // Can change the answer: a backed-off relaunch loop starts over at once (BabApps item 143).
            endBackoff(BackoffEnd.WIFI_LOST)
            wifiLostSinceRegistration = true
            // A listener the pairing refresh left open is closed over loopback now, whatever network is left (BabApps #496, round 2).
            com.baba.callvault.integrations.adb.DuringCallsWd.requestPairingClose(applicationContext, com.baba.callvault.integrations.adb.PairingRefreshRunner.CloseTrigger.NETWORK)
        }

        // Addresses or routes: a real change moves the generation (it can end a refusal); an IPv6 RA or DNS refresh does not.
        override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
            // Never evidence for the attribution; moves the generation only when addresses or routes really differ.
            val signature = linkProperties.linkAddresses.map { it.address.hostAddress }.sorted().joinToString(",") + "|" +
                linkProperties.routes.map { it.toString() }.sorted().joinToString(",")
            linkChanges.noteLinkProperties(SystemClock.elapsedRealtime(), signature)
        }

        // Fires often (signal strength), so only a changed readable identity counts; see [WifiLinkChangeTracker.noteIdentity].
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val bssid = (networkCapabilities.transportInfo as? android.net.wifi.WifiInfo)?.bssid
                ?.takeIf { it != "02:00:00:00:00:00" }.orEmpty()
            linkChanges.noteIdentity(SystemClock.elapsedRealtime(), "${network.networkHandle}|$bssid")
        }

        override fun onAvailable(network: Network) {
            if (!usesAdb()) return
            com.baba.callvault.integrations.adb.DuringCallsWd.requestPairingClose(applicationContext, com.baba.callvault.integrations.adb.PairingRefreshRunner.CloseTrigger.NETWORK)
            linkChanges.note(SystemClock.elapsedRealtime(), "onAvailable")
            // Let Android finish its own "Wi-Fi changed" handling of the switch first.
            // Never sooner than 30 s after the last approval began (R16); a join inside that window is delayed, not dropped.
            watchdogHandler.removeCallbacks(approveJoinedWifi)
            watchdogHandler.postDelayed(
                approveJoinedWifi,
                WifiApprovalSpacing.delayMs(SystemClock.elapsedRealtime(), lastApprovalStartedAtMs, WIFI_JOIN_SETTLE_MS),
            )
            requestEarlyAdbdCheck(AdbdEarlyCheckTrigger.WIFI_JOINED)
            MicOpAutoHeal.onWayBackMayHaveAppeared(applicationContext, MicOpHealPolicy.Trigger.WIFI_JOINED)
            // A recorder that is down (a boot that began before Wi-Fi associated) otherwise waits for the next tick
            // or two to notice (review C48). Asks the ordinary un-forced relaunch, so the throttle, the Wi-Fi and
            // readiness stand-downs, the user-off rules and the call guards all still apply.
            pairingProbe.nudge()
            watchdogHandler.removeCallbacks(relaunchAfterWifiJoin)
            watchdogHandler.postDelayed(relaunchAfterWifiJoin, WIFI_JOIN_SETTLE_MS)
            // A new Wi-Fi can change the answer, so a backed-off relaunch loop starts over at once (BabApps item 143).
            endBackoff(BackoffEnd.WIFI_JOINED)
            // The callback also fires for a Wi-Fi that was already up when it was registered (every service start):
            // that is not a join, and it must not arm the toggle (review H1).
            if (isRealWifiJoin()) {
                WifiJoinRecoveryPolicy.shared.onJoin()
                DuringCallsWd.onWifiJoined() // G04-E (#124): a new network is checked once, with no call up
            }
        }
    }

    /** Ends the "no connect service" retry backoff because something that can change the answer happened. */
    private fun endBackoff(why: BackoffEnd) {
        if (ConnectServiceBackoff.shared.reset()) journal(SafeLine.of(KeepAliveLines.BO_ENDED, Arg.line(SafeLine.of(why.template))))
    }

    /** The same, after an early adbd check: the trigger is in the line. */
    private fun endBackoff(trigger: AdbdEarlyCheckTrigger) {
        if (ConnectServiceBackoff.shared.reset()) journal(SafeLine.of(KeepAliveLines.BO_ENDED, Arg.line(SafeLine.of(KeepAliveLines.BO_EARLY_CHECK, Arg.line(KeepAliveJoinWords.trigger(trigger))))))
    }

    /** An always-on line (the journal in every debug report) that also goes to the debug log. */
    private fun journal(line: SafeLine) {
        TransportTimeline.event(applicationContext, line)
        AppLogger.i(TAG, line.render())
    }

    /** True from registering the Wi-Fi callback while Wi-Fi was already up, until Wi-Fi is lost: its first onAvailable replays an existing network, not a join. */
    @Volatile private var wifiWasUpAtRegistration = false
    @Volatile private var wifiLostSinceRegistration = false

    /** Whether this onAvailable is a real join (BabApps item 143 review H1). */
    private fun isRealWifiJoin(): Boolean = !(wifiWasUpAtRegistration && !wifiLostSinceRegistration)

    /**
     * The last step of an un-forced relaunch, still inside its [rewarmGate] slot (BabApps item 143, review H1): switches
     * Wireless debugging off and on once, so Android looks at the network again, but ONLY when a Wi-Fi join was seen
     * before this relaunch began, this relaunch has finished, the recorder is still down and the cause was "no connect
     * service" ([noService]). Every refusal is a named line in the journal. Runs on the relaunch thread.
     */
    private fun joinToggleStep(joinAtStart: Long, noService: Boolean) {
        val prefs = AppPreferences(applicationContext)
        val decision = WifiJoinRecoveryPolicy.shared.decide(
            join = joinAtStart,
            recorderAlive = isDaemonAlive(),
            wifiConnected = WifiState.of(applicationContext) == WifiState.CONNECTED,
            wirelessDebuggingOn = AdbShell.isWirelessDebuggingEnabled(applicationContext),
            wirelessDebuggingOffByUser = prefs.wasWirelessDebuggingTurnedOffByUser(),
            hasGrant = AdbShell.hasWriteSecureSettings(applicationContext),
            loopbackArmed = AdbShell.isLoopbackArmed(applicationContext),
            wirelessDebuggingReadable = WirelessDebuggingReading.rawApp(applicationContext) != null,
            adbMode = usesAdb(),
            callInProgress = isCallInProgressNow(),
            refusalStands = refusalLatch.blocks(WifiIdentity.of(applicationContext), linkChanges.generation),
            relaunchEndedNoService = noService,
            neverTurnOff = prefs.isWirelessDebuggingNeverTurnOff(),
        )
        if (decision != WifiJoinRecoveryPolicy.Decision.TOGGLE) {
            // Quiet for the ordinary relaunch that has nothing to do with a join; a line only when a join is waiting.
            if (joinAtStart > 0L && decision != WifiJoinRecoveryPolicy.Decision.ALREADY_TRIED) {
                journal(SafeLine.of(KeepAliveLines.WJ_NOT_TOGGLING, Arg.seq(joinAtStart), Arg.line(KeepAliveJoinWords.decision(decision)), Arg.line(ConnectPortFinder.lastOutcome)))
            }
            return
        }
        WifiJoinRecoveryPolicy.shared.markToggled(joinAtStart)
        journal(SafeLine.of(KeepAliveLines.WJ_TOGGLING, Arg.seq(joinAtStart), Arg.line(ConnectPortFinder.lastOutcome)))
        val result = AdbShell.toggleWirelessDebuggingForJoin(
            applicationContext,
            mayWriteNow = {
                // The last look before the first write.
                val reason = when {
                    !isRunning || !watchersForAdb -> ToggleAbort.SERVICE_STOPPING
                    !usesAdb() -> ToggleAbort.MODE_CHANGED
                    isCallInProgressNow() -> ToggleAbort.CALL_IN_PROGRESS
                    prefs.wasWirelessDebuggingTurnedOffByUser() || AdbShell.userOffPending.isPending() -> ToggleAbort.USER_SWITCHED_OFF
                    else -> null
                }
                if (reason != null) journal(SafeLine.of(KeepAliveLines.WJ_ABORTED, Arg.seq(joinAtStart), Arg.line(SafeLine.of(reason.template))))
                reason == null
            },
            callUp = { isCallInProgressNow() },
        )
        when (result) {
            AdbShell.JoinToggle.ON_AFTER_TOGGLE -> {
                journal(SafeLine.of(KeepAliveLines.WJ_ON_AGAIN, Arg.seq(joinAtStart)))
                watchdogHandler.removeCallbacks(retryAfterJoinToggle)
                watchdogHandler.postDelayed(retryAfterJoinToggle, JOIN_RETRY_DELAY_MS)
            }
            AdbShell.JoinToggle.ANDROID_PUT_IT_BACK_OFF -> {
                // The same typed refusal the relaunch records: terminal until the network changes or the user switches it on.
                refusalLatch.onRefused(WifiIdentity.of(applicationContext), linkChanges.generation)
                journal(SafeLine.of(KeepAliveLines.WJ_PUT_BACK_OFF, Arg.seq(joinAtStart)))
                watchdogHandler.post { updateNotification(isDaemonAlive()) }
            }
            AdbShell.JoinToggle.WRITE_FAILED -> {
                journal(SafeLine.of(KeepAliveLines.WJ_WRITE_FAILED, Arg.seq(joinAtStart)))
            }
            AdbShell.JoinToggle.BUSY ->
                journal(SafeLine.of(KeepAliveLines.WJ_BUSY, Arg.seq(joinAtStart)))
            AdbShell.JoinToggle.VETOED_AT_WRITE -> Unit // the reason was journalled by the last look
        }
        if (result == AdbShell.JoinToggle.ON_AFTER_TOGGLE || result == AdbShell.JoinToggle.ANDROID_PUT_IT_BACK_OFF) {
            checkJoin = joinAtStart
            watchdogHandler.removeCallbacks(checkAfterToggleRunnable)
            watchdogHandler.postDelayed(checkAfterToggleRunnable, JOIN_CHECK_AFTER_MS)
        }
    }

    @Volatile private var checkJoin = 0L

    /** The ordinary un-forced relaunch, once the join toggle has been made. Named so teardown can remove it. */
    private val retryAfterJoinToggle = Runnable { if (isRunning) maybeRewarm() }

    /**
     * Puts back a join toggle that was cut short ([AdbShell.recoverInterruptedJoinToggle]). Off the main thread: called from
     * the thread of the tick's timeline snapshot and from the relaunch thread. Tried again at EVERY tick while a marker is
     * pending (busy lock, another mode, a refused write); a stale marker never writes the switch, it only restores ownership.
     */
    private fun recoverInterruptedToggle(why: RecoverWhy) {
        if (!isRunning) return
        AdbShell.recoverInterruptedJoinToggleLine(
            applicationContext, adbMode = usesAdb(),
            onAndroidRefused = { refusalLatch.onRefused(WifiIdentity.of(applicationContext), linkChanges.generation) },
        )?.let { journal(SafeLine.of(KeepAliveLines.WJ_RECOVERY, Arg.line(SafeLine.of(why.template)), Arg.line(it))) }
    }

    /** About a minute after the toggle: say whether it worked, and if not, what the connect search last said. */
    private val checkAfterToggleRunnable = Runnable {
        if (isRunning) checkAfterToggle(checkJoin)
    }

    /** A call is up right now, asked fresh; unreadable counts as up, because switching Wireless debugging during a call costs a recording. */
    private fun isCallInProgressNow(): Boolean =
        runCatching { com.baba.callvault.system.updates.CallInProgressGate.isCallInProgress(applicationContext) }.getOrDefault(true)

    /** About a minute after the toggle: say whether it worked, and if not, what the connect search last said. */
    private fun checkAfterToggle(join: Long) {
        if (isDaemonAlive()) {
            journal(SafeLine.of(KeepAliveLines.WJ_UP, Arg.seq(join), Arg.seconds(JOIN_CHECK_AFTER_MS / 1000), Arg.line(ConnectPortFinder.lastOutcome)))
        } else {
            journal(
                SafeLine.of(
                    KeepAliveLines.WJ_STILL_NONE, Arg.seq(join), Arg.seconds(JOIN_CHECK_AFTER_MS / 1000),
                    Arg.flag(AdbShell.isWirelessDebuggingEnabled(applicationContext)), Arg.code(WifiState.of(applicationContext)),
                    Arg.count(ConnectServiceBackoff.shared.streak()), Arg.line(ConnectPortFinder.lastOutcome),
                ),
            )
        }
    }

    private val relaunchAfterWifiJoin = Runnable {
        val alive = isDaemonAlive()
        if (!RewarmDecisions.shouldRelaunchOnWifiJoin(usesAdb(), alive)) return@Runnable
        AppLogger.i(TAG, "keep-alive: Wi-Fi joined while the recorder is down — asking for a relaunch")
        maybeRewarm()
    }

    /** Android's refusal of Wireless debugging on the current network, terminal until it changes or the user acts (audit #14). */
    private val refusalLatch = com.baba.callvault.integrations.adb.WirelessDebuggingRefusalLatch.shared

    /** When the Wi-Fi link last changed, so a switch-off near one is Android's, not the user's (audit #10). */
    private val linkChanges = com.baba.callvault.integrations.adb.WifiLinkChangeTracker()

    /** The last Wireless-debugging value the observer saw (null before the first), and when it last saw "on". */
    @Volatile private var lastSeenWirelessDebuggingOn: Boolean? = null

    @Volatile private var lastWirelessDebuggingOnAtMs = 0L

    /** When a Wi-Fi network was last lost; tells Android's "Wi-Fi changed" switch-off from the user's. */
    @Volatile
    private var lastWifiLostAtMs = 0L

    private fun wifiLostRecently(): Boolean =
        lastWifiLostAtMs != 0L && SystemClock.elapsedRealtime() - lastWifiLostAtMs < WIFI_LOST_WINDOW_MS

    /** When the last approval began (elapsed realtime), for [WifiApprovalSpacing]; null before the first. */
    @Volatile
    private var lastApprovalStartedAtMs: Long? = null

    private val approveJoinedWifi = Runnable {
        if (!usesAdb() || !AppPreferences(applicationContext).isWifiNetworkAutoApproveEnabled()) return@Runnable
        val wifiNow = WifiState.of(applicationContext)
        if (!WifiApprovalSpacing.shouldStart(wifiNow)) {
            AppLogger.i(TAG, "Wi-Fi approval skipped: no Wi-Fi right now; the next join retries after its settle time")
            return@Runnable
        }
        lastApprovalStartedAtMs = WifiApprovalSpacing.recordStart(lastApprovalStartedAtMs, SystemClock.elapsedRealtime(), wifiNow)
        Thread {
            if (!usesAdb()) return@Thread
            runCatching {
                if (AdbShell.approveCurrentNetworkIfWanted(applicationContext)) {
                    AppLogger.i(TAG, "Joined a Wi-Fi: approved it for Wireless debugging")
                }
            }.onFailure { AppLogger.w(TAG, "Could not approve the joined Wi-Fi: ${it.message}") }
        }.apply { isDaemon = true; name = "cv-wifi-approve" }.start()
    }

    /**
     * Watches the Developer options master toggle for the same reason as [usbDebuggingObserver]: with
     * it off, Wireless debugging cannot function and the daemon cannot run — a user-caused unrecordable
     * window that must be recorded the instant it opens, not discovered the next time the user happens
     * to open CallVault.
     */
    private val developerOptionsObserver = object : ContentObserver(watchdogHandler) {
        override fun onChange(selfChange: Boolean) {
            if (!usesAdb()) return
            if (!DeveloperOptions.isExplicitlyDisabled(applicationContext)) return
            restartObservationWindow("Developer options switched off")
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        // #411 (§2.4): a ring is looked at at once, past the early-check gate. Cleared in onDestroy, never set again after it.
        RecorderRingPing.handler = ringHandler
        DuringCallsWd.onStatusChanged = { watchdogHandler.post { if (!serviceDestroyed) updateNotification(isDaemonAlive()) } }
        DuringCallsWd.postDelayed = { ms -> watchdogHandler.removeCallbacks(duringCallsWork); watchdogHandler.postDelayed(duringCallsWork, ms) }
        AppPauseWatch.start(applicationContext)
        ensureOwnChannel()

        // The debugging switches are our embedded ADB's business only. This service outlives a mode switch, so the
        // watchers are reconciled with the mode now and again at every start and tick (P1a review).
        reconcileAdbWatchers(WatchWhy.CREATE)
    }

    /** True while the debugging-switch observers, screen receiver and Wi-Fi callback are registered. */
    @Volatile private var watchersForAdb = false

    /** Registers or drops the ADB watchers so they match the mode as it is NOW; one always-on line per change. */
    private fun reconcileAdbWatchers(why: WatchWhy) {
        when (KeepAlivePolicy.reconcileWatchers(watchersForAdb, usesAdb())) {
            KeepAlivePolicy.WatcherAction.NONE -> return
            KeepAlivePolicy.WatcherAction.REGISTER -> registerAdbWatchers()
            KeepAlivePolicy.WatcherAction.UNREGISTER -> unregisterAdbWatchers()
        }
        val state = if (watchersForAdb) KeepAliveLines.WT_REGISTERED else if (usesAdb()) KeepAliveLines.WT_FAILED else KeepAliveLines.WT_DROPPED
        val line = SafeLine.of(KeepAliveLines.WT_LINE, Arg.line(SafeLine.of(state)), Arg.line(SafeLine.of(why.template)), Arg.code(AppPreferences(applicationContext).getPrivilegedMode()))
        AppLogger.i(TAG, line.render())
        // A registration that keeps failing is retried every tick; say so once, not once a minute, in the always-on file.
        val repeatedFailure = usesAdb() && !watchersForAdb && watcherFailureLogged
        if (usesAdb() && !watchersForAdb) watcherFailureLogged = true else if (watchersForAdb) watcherFailureLogged = false
        if (!repeatedFailure) runCatching { UsbDebuggingEvents.record(applicationContext, line) }
    }

    private var watcherFailureLogged = false

    /** Hears the phone shutting down and asks the live recorder to switch Wireless debugging on (BabApps #407). */
    private val shutdownReceiver = ShutdownWdReceiver()
    @Volatile private var shutdownReceiverRegistered = false

    /** Runs on the watch thread when the watchers have just been registered. */
    private fun baselineWirelessDebugging() {
        if (!usesAdb() || wdWatch.stopped) return
        // BEFORE the registration: it marks the ledger's value unknown when the earlier watch died (a crash, a reboot).
        val snapshot = runCatching { com.baba.callvault.integrations.adb.WdLedger.of(applicationContext).also { it.captureBootSnapshot() }.bootSnapshot }.getOrNull()
        WirelessDebuggingReading.onWatchersRegistered(applicationContext)
        WirelessDebuggingReading.learnRedaction(applicationContext)
        val first = WirelessDebuggingReading.stateWithRetry(applicationContext, attempts = 3, pauseMs = 700)
        // What the recorder saw while this app was not watching, read in order and BEFORE any gap decision (BabApps #454): through the same rule table as a live change.
        val daemon = runCatching {
            val value = when (first) { WdState.ON -> 1; WdState.OFF -> 0; WdState.UNKNOWN, WdState.NO_INFO -> null }
            com.baba.callvault.integrations.adb.WdDaemonRecords.consume(applicationContext, value).also {
                com.baba.callvault.integrations.adb.WdDaemonReplay.apply(applicationContext, it.unseenChanges)
                // AFTER the replay is applied: a death in between replays it again instead of losing it.
                com.baba.callvault.integrations.adb.WdDaemonRecords.commit(applicationContext, it)
            }
        }.onFailure { AppLogger.w(TAG, "Could not read the recorder's Wireless debugging records: ${it.javaClass.simpleName}") }.getOrNull()
        // The first look after a boot (BabApps #408): needs no recorder where the app's own read can be trusted.
        runCatching { ShutdownWdHook.firstLookAfterBoot(applicationContext, first) }
            .onFailure { AppLogger.w(TAG, "Could not take the first look after the boot: ${it.message}") }
        // The process died earlier in THIS boot and the switch reads off where the ledger last saw it on: a gap. Asked about unless the recorder's records PROVE what happened
        // in it (covered, and the replay above settled it); a recorder that cannot be read, that restarted, or whose copy went stale proves nothing.
        runCatching {
            val covered = daemon?.coverage == com.baba.callvault.integrations.adb.WdDaemonRecords.Coverage.COVERED
            if (WirelessDebuggingReading.lastRegistrationGapThisBoot && first == WdState.OFF && snapshot?.value == 1 && !covered) {
                ShutdownWdHook.askForGapOff(applicationContext, SafeLine.of(WdLines.WHY_PROCESS_DIED_GAP))
            }
        }.onFailure { AppLogger.w(TAG, "Could not judge an off found after a process restart: ${it.javaClass.simpleName}") }
        // Back from another mode (Shizuku): an on we owned is only ours while it still reads the same; otherwise it is never released (BabApps #434).
        runCatching {
            val read = when (first) { WdState.ON -> 1; WdState.OFF -> 0; WdState.UNKNOWN, WdState.NO_INFO -> null }
            // At every start of the watch, not only after another mode: a read that differs from the ledger, or cannot be read, drops ownership.
            if (com.baba.callvault.integrations.adb.WdLedger.of(applicationContext).reconcileAtWatchStart(read, com.baba.callvault.integrations.adb.WdAwayWatch.takeSawChange())) {
                TransportTimeline.event(applicationContext, SafeLine.of(KeepAliveLines.TL_WD_NOT_OURS))
            }
            com.baba.callvault.integrations.adb.WdAwayWatch.stop(applicationContext)
            // A question that was never put (an old flag migrated to ASKING, or the process died first) goes up now.
            com.baba.callvault.integrations.adb.WdAsking.askIfDue(applicationContext)
        }.onFailure { AppLogger.w(TAG, "Could not settle the Wireless debugging ledger at the baseline: ${it.javaClass.simpleName}") }
        when (first) {
            // On: the next off will be seen as one. Off: seen, but nothing says whose it was, so no proof.
            WdState.ON -> { lastSeenWirelessDebuggingOn = true; lastWirelessDebuggingOnAtMs = SystemClock.elapsedRealtime() }
            WdState.OFF -> lastSeenWirelessDebuggingOn = false
            WdState.UNKNOWN, WdState.NO_INFO -> Unit
        }
    }

    private fun registerAdbWatchers() {
        serviceDestroyed = false
        wdWatch.start()
        // Per successful registration, so a failed one is retried at the next reconcile (the flag stays false until
        // all three have worked; registering an observer twice is harmless, and unregister tolerates a missing one).
        // No history carries over from before this registration: a value missed while unregistered is not "seen".
        lastSeenWirelessDebuggingOn = null
        lastWirelessDebuggingOnAtMs = 0L
        val observers = runCatching {
            contentResolver.registerContentObserver(Settings.Global.getUriFor("adb_enabled"), false, usbDebuggingObserver)
            contentResolver.registerContentObserver(Settings.Global.getUriFor("adb_wifi_enabled"), false, wirelessDebuggingObserver)
            contentResolver.registerContentObserver(Settings.Global.getUriFor("development_settings_enabled"), false, developerOptionsObserver)
        }.onFailure { AppLogger.w(TAG, "Could not watch the debugging switches: ${it.message}") }.isSuccess
        // A hidden key an app cannot read may still announce that it changed. Not part of the success flag: if this fails the
        // verdict still comes from the tick and from every revival, just later.
        runCatching { contentResolver.registerContentObserver(Settings.Secure.getUriFor(AutoBlocker.KEY_BLOCKED_ADB), false, autoBlockerObserver) }
            .onFailure { AppLogger.w(TAG, "Could not watch Samsung's Auto Blocker key: ${it.message}") }
        val screen = runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                screenReceiver,
                android.content.IntentFilter().apply {
                    addAction(android.content.Intent.ACTION_SCREEN_OFF)
                    addAction(android.content.Intent.ACTION_SCREEN_ON)
                    addAction(android.content.Intent.ACTION_USER_PRESENT)
                    addAction(ACTION_USB_STATE)
                },
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure { AppLogger.w(TAG, "Could not watch the screen: ${it.message}") }.isSuccess
        // ACTION_SHUTDOWN is sent to receivers registered in code only (BabApps #407). A failure here does not undo the
        // other watchers: this is the last chance for a shell to write, not a reason to drop the rest.
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                this, shutdownReceiver, ShutdownWdReceiver.filter(), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            shutdownReceiverRegistered = true
        }.onFailure { AppLogger.w(TAG, "Could not listen for shutdown: ${it.message}") }
        linkChanges.startWatching(SystemClock.elapsedRealtime())
        wifiWasUpAtRegistration = WifiState.of(applicationContext) == WifiState.CONNECTED
        wifiLostSinceRegistration = false
        val wifi = runCatching {
            getSystemService(ConnectivityManager::class.java)?.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                wifiJoinCallback,
            )
        }.onFailure { AppLogger.w(TAG, "Could not watch for Wi-Fi joins: ${it.message}") }.isSuccess
        watchersForAdb = observers && screen && wifi
        // The proof starts empty with every watch, and a baseline read says where the switch stands now; both on the watch
        // thread, in order with any change that arrives next (BabApps #407).
        if (watchersForAdb) wdWatch.post(Runnable { baselineWirelessDebugging() })
        // The process just started (or the service did): a listener left open by an earlier hop is closed once, now (BabApps #496, round 2).
        if (watchersForAdb) com.baba.callvault.integrations.adb.DuringCallsWd.requestPairingClose(applicationContext, com.baba.callvault.integrations.adb.PairingRefreshRunner.CloseTrigger.PROCESS_START)
        // Partly registered is worse than not at all (a retry would double-register): undo, and retry next reconcile.
        if (!watchersForAdb) unregisterAdbWatchers()
    }

    private fun unregisterAdbWatchers() {
        watchersForAdb = false
        runCatching { unregisterReceiver(screenReceiver) }
        if (shutdownReceiverRegistered) runCatching { unregisterReceiver(shutdownReceiver) }
        shutdownReceiverRegistered = false
        runCatching { contentResolver.unregisterContentObserver(usbDebuggingObserver) }
        runCatching { contentResolver.unregisterContentObserver(wirelessDebuggingObserver) }
        runCatching { contentResolver.unregisterContentObserver(developerOptionsObserver) }
        runCatching { contentResolver.unregisterContentObserver(autoBlockerObserver) }
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(wifiJoinCallback) }
        watchdogHandler.removeCallbacks(approveJoinedWifi)
        watchdogHandler.removeCallbacks(relaunchAfterWifiJoin)
        watchdogHandler.removeCallbacks(earlyConfirmRunnable)
        watchdogHandler.removeCallbacks(retryAfterJoinToggle)
        watchdogHandler.removeCallbacks(checkAfterToggleRunnable)
        // A verdict still settling is dropped with the watchers (onDestroy, or a switch to Shizuku mode).
        wdWatch.removeCallbacks(wdOffSettler)
        AdbShell.userOffPending.clear()
        // What was seen no longer describes what comes next: the proof goes with the watch.
        wdWatch.post(Runnable { WirelessDebuggingReading.onWatchersUnregistered(applicationContext) })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // It runs in every mode now (P1a), so there is nothing to stand down for. The ADB daemon guarantee is kept
        // elsewhere: every ADB path here is gated on usesAdb(), which reads the mode each time, so a keep-alive
        // left over from standalone cannot relaunch our daemon in Shizuku mode (the OP9 bug).
        // BabApps #505: startForeground FIRST, on every start path. Android kills the app 10 s after startForegroundService()
        // unless it is called, so nothing that can wait (logging, watcher registration) runs before it.
        val startedForeground = runCatching {
            // While a call is recorded the shared notification shows the recording, with its controls;
            // starting here must not swap that for "Ready". See [SharedStatusNotice]. Unless that notice's channel
            // is missing: it would crash the app (review N22), so "Ready" it is, on a channel just made sure of.
            startForeground(
                NOTIF_ID,
                ForegroundNoticeChannel.noticeForStart(applicationContext, buildNotification(RecorderConnection.isConnected), ::ensureOwnChannel),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
            logNoticePost("service start (startForeground)")
        }.onFailure { AppLogger.e(TAG, "keep-alive startForeground failed", it) }.isSuccess
        logDecisionIfChanged(applicationContext)
        reconcileAdbWatchers(WatchWhy.START_COMMAND)
        if (intent?.getBooleanExtra(EXTRA_AFTER_BOOT, false) == true) bootStartTick.arm()
        if (!startedForeground) {
            // Nothing else would start it again (review R3): queue a bounded retry before giving up.
            KeepAliveRetry.schedule(
                applicationContext,
                (intent?.getIntExtra(EXTRA_RETRY_ATTEMPT, 0) ?: 0) + 1,
                KeepAliveRetry.Why.START_FOREGROUND_FAILED,
            )
            // Told at once, from outside this dying instance (G07 §2.1).
            val app = applicationContext
            KeepAliveStartLog.worker { KeepAliveDownNotice.evaluateAndPost(app, KeepAliveDownNotice.Trigger.START_FOREGROUND_FAILED) }
            KeepAliveBackupAlarm.armAsync(app, KeepAliveBackupAlarm.ArmWhy.START_FOREGROUND_FAILED) // #362: re-checked even if no retry runs
            stopSelf()
            return START_NOT_STICKY
        }
        // Up in the foreground: a queued retry would only wake the app for nothing (BabApps #421).
        KeepAliveRetry.cancelIfPending(applicationContext)
        if (!onForegroundStarted(intent)) return START_NOT_STICKY
        // A recorded call has let go of the shared notification. Android does not cancel an id this service
        // still holds, so the recording's content would stay up after the call unless "Ready" goes back.
        // Set before the VoIP actions below return early: an instance started by one of them used to never
        // put "Ready" back. The second, delayed look catches a recording post that system_server delivers
        // after this one (LAVA LXX508) — see [healSharedNotice].
        // The app-call recording notice is posted through this service's startForeground, not notify() (C23, Q49).
        // A notice on a missing channel would crash the app later, uncatchably (review N22); false → notify().
        SharedStatusNotice.foregroundPoster = { notification ->
            ForegroundNoticeChannel.postAsForeground(applicationContext, notification, ::startOwnForeground)
        }
        SharedStatusNotice.onReleased = {
            watchdogHandler.post {
                // Another recorded call still holds the id (review C23): put ITS notice back, through startForeground
                // (Q49), not "Ready", or its Pause, Mark and Stop are gone for the rest of the call.
                val held = SharedStatusNotice.heldNotification
                if (held != null) repostHeldAsForeground(held) else updateNotification(isDaemonAlive())
            }
            watchdogHandler.removeCallbacks(healSharedNoticeRunnable)
            watchdogHandler.postDelayed(healSharedNoticeRunnable, SHARED_NOTICE_HEAL_DELAY_MS)
            // The call is over: close an off-Wi-Fi listener that was left open when the setting went off during it (audit #15).
            OfflineRecording.runPendingDisarmAsync(applicationContext, DisarmTrigger.CALL_ENDED, callJustEnded = true)
        }
        // The Record button on the "Ask me" prompt. Handled after startForeground above, so the
        // service is always in a legal foreground state before any work begins.
        // Stop, Pause and Resume on the app-call notice, behind the API 30 lock fence (W3-G13 §2.1).
        if (LockScreenActions.serviceOf(intent?.action) == DaemonKeepAliveService::class.java) {
            if (!heldByLockFence(intent!!)) handleVoipButton(intent.action!!)
            return START_STICKY
        }
        if (intent?.action == ACTION_VOIP_FLAG_MOMENT) {
            VoipRecordingCoordinator.markMoment(applicationContext)
            return START_STICKY
        }
        if (intent?.action == ACTION_VOIP_RECORD_NOW) {
            // The prompt outlives a killed process, so this tap may be what started the service: start detection first, or
            // the tap meets a detector that has not looked for the call yet (sweep H2). The sync() below is idempotent.
            voipDetector?.onRecordTap()
        }
        if (intent?.action == ACTION_CARRIER_CALL_STARTED) {
            voipDetector?.abortForCarrierCall()
        }

        // Recover the INSTANT the daemon dies (binder linkToDeath) — don't wait for the next poll.
        // On a real incoming call this is what races (and hopefully beats) the call after a long idle.
        RecorderConnection.onDeath = { onDaemonDiedImmediate() }
        // And say "ready" the moment any recorder connects, whoever started it.
        RecorderConnection.onConnected = {
            // A fresh binder: the Shizuku bind count clears and its 10-minute death window starts (§3.2).
            com.baba.callvault.server.ShizukuRecorderHealth.onConnected(SystemClock.elapsedRealtime())
            ShizukuDownDiagnosis.onRecorderUp()
            // A fresh recorder: what the last one answered no longer holds, so the USB read is due at once (G07-E).
            if (usesAdb()) syncShellUsbRead(force = true)
            // Whoever brought it up, the "no connect service" run is over.
            if (ConnectServiceBackoff.shared.recordConnected()) journal(SafeLine.of(KeepAliveLines.BO_ENDED, Arg.line(SafeLine.of(BackoffEnd.RECORDER_CONNECTED.template))))
            // The phone's log around a USB-debugging-off event can only be read once the recorder is back.
            Thread {
                runCatching { UsbDebuggingRestorer.captureLogsIfPending(applicationContext) }
                    .onFailure { AppLogger.w(TAG, "Could not capture the USB-debugging log window: ${it.message}") }
                // The recorder is back: say what the phone made of Wireless debugging across the reboot (BabApps #407/#408),
                // and take down the request to switch it on by hand.
                runCatching { WirelessDebuggingReading.learnRedaction(applicationContext) }
                runCatching { ShutdownWdHook.reportAfterBoot(applicationContext) }
                    .onFailure { AppLogger.w(TAG, "Could not report the shutdown record: ${it.message}") }
                // An off nothing could explain while no recorder was there to look: the recorder that is up now looks back (BabApps #434).
                runCatching { com.baba.callvault.integrations.adb.WdRetroLook.run(applicationContext) }
                    .onFailure { AppLogger.w(TAG, "Could not look back at the Wireless debugging off: ${it.javaClass.simpleName}") }
                runCatching { SilentFailureNotifier.clearWirelessDebuggingSwitchOnRequest(applicationContext) }
            }.apply { isDaemon = true; name = "cv-usb-off-log" }.start()

            watchdogHandler.post {
                val alive = isDaemonAlive()
                if (alive != (lastReady == true)) {
                    lastReady = alive
                    updateNotification(alive)
                    AppLogger.d(TAG, "keep-alive: recorder connected; daemon alive=$alive")
                }
            }
        }
        // VoIP detection lives here rather than in its own component: this service is already a
        // permanent foreground presence, so watching for VoIP calls costs no extra process and no
        // second notification, and VoIP gets exactly the same lifetime as carrier recording.
        voipDetector?.sync()

        // Kick the watchdog now (first tick warms the daemon immediately if it's cold).
        lastReady = null
        watchdogHandler.removeCallbacks(watchdog)
        watchdogHandler.post(watchdog)
        // START_STICKY: if the OS kills us under pressure, restart so the daemon anchor comes back.
        return START_STICKY
    }

    /**
     * The keep-alive is up in the foreground (G07-A): the down notice goes (on the worker; a cancel, never a flag). A tap on
     * Restart now (4741 or 4733) is a plain start: it passes the same STOPPED rule as every start. False when it must not stay.
     */
    private fun onForegroundStarted(intent: Intent?): Boolean {
        val app = applicationContext
        KeepAliveStartLog.worker { KeepAliveDownNotice.clear(app); KeepAliveGiveUp.forget(app) }
        KeepAliveBackupAlarm.onStartedAsync(app) // a back-off in progress is over (#362)
        if (intent?.action != KeepAliveDownNotice.ACTION_RESTART_FROM_NOTICE) return true
        if (runCatching { AppPreferences(app).getRecordingState() == RecordingState.STOPPED }.getOrDefault(false)) {
            KeepAliveDownNotice.logAsync(app, com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.KeepAliveLines.DN_RESTART_STOPPED))
            stop(app)
            return false
        }
        KeepAliveDownNotice.logAsync(app, com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.KeepAliveLines.DN_RESTART_STARTED))
        return true
    }

    /**
     * Called from [RecorderConnection.onDeath] the moment the daemon binder dies — an authoritative
     * "process gone" signal (linkToDeath only fires on real death). Relaunch immediately, skipping the
     * poll interval AND the debounce. Posted to the handler so we're off the binder thread.
     */
    private val earlyAdbdGate = AdbdEarlyCheckPolicy.Gate()

    /** The ring's hook (§2.4): no I/O on the caller's thread; the early check runs on its own and pings there. */
    private val ringHandler: () -> Unit = {
        when {
            serviceDestroyed -> RecorderRingPing.notStarted()
            // Round 2 (L2): said, not silent; the early check is ADB-only.
            !usesAdb() -> {
                RecorderRingPing.notStarted()
                if (!shizukuRingSaid) { shizukuRingSaid = true; TransportTimeline.event(applicationContext, SafeLine.of(KeepAliveLines.TL_RING_NO_PING)) }
            }
            ringGate.admit(SystemClock.elapsedRealtime()) -> requestEarlyAdbdCheck(AdbdEarlyCheckTrigger.RINGING)
        }
    }

    /** G04-E (#124): the delayed network check or release after a call end or a Wi-Fi join; one worker, never on this thread. */
    private val duringCallsWork = Runnable { if (!serviceDestroyed) DuringCallsWd.requestWork(applicationContext) }

    /** One early check per ring (Kotlin L, round 2): a ring is delivered more than once. */
    private val ringGate = AdbdEarlyCheckPolicy.Gate(AdbdEarlyCheckPolicy.RING_GAP_MS)
    @Volatile private var shizukuRingSaid = false

    /** The confirming look, as a named Runnable so teardown can remove it. */
    @Volatile private var pendingConfirmTrigger: AdbdEarlyCheckTrigger? = null
    private val earlyConfirmRunnable = Runnable { pendingConfirmTrigger?.let { requestEarlyAdbdCheck(it, confirming = true) } }

    /**
     * Audit #4: looks at adbd now, off the main thread, instead of at the next minute tick, and asks the guarded revival to
     * act on what it sees; a first stopped look is confirmed once, [AdbdEarlyCheckPolicy.CONFIRM_DELAY_MS] later. Every look is
     * logged (the debug log always, the timeline when adbd reads stopped). Never cycles during a call, behind a connected
     * recorder, or ahead of the back-off: those vetoes live in the revival.
     */
    private fun requestEarlyAdbdCheck(trigger: AdbdEarlyCheckTrigger, confirming: Boolean = false) {
        val ring = trigger == AdbdEarlyCheckTrigger.RINGING
        if (!usesAdb() || (!confirming && !AdbdEarlyCheckPolicy.bypassesGate(trigger) && !earlyAdbdGate.admit(SystemClock.elapsedRealtime()))) {
            if (ring) RecorderRingPing.notStarted()
            return
        }
        Thread {
            var relaunch = AdbdEarlyCheckPolicy.Relaunch.NONE
            runCatching {
                if (duringCallsStandsDown(trigger)) return@runCatching // preference read: off the main thread
                endBackoff(trigger) // item 143
                val facts = earlyLookFacts(trigger, confirming)
                relaunch = facts.relaunch
                if (!AdbdEarlyCheckPolicy.shouldRun(
                        usesAdb = usesAdb(),
                        recordingSwitchedOff = facts.recordingOff,
                        recorderAlive = facts.recorderAlive,
                    )
                ) return@runCatching
                // G04-E (#124): a ring that cannot arm (no Wi-Fi, a network that never allowed Wireless debugging, the user's off) goes no further.
                if (ring && !confirming && DuringCallsWd.vetoRing(applicationContext)) {
                    relaunch = AdbdEarlyCheckPolicy.Relaunch.NONE
                    return@runCatching
                }
                val state = AdbShell.adbdState()
                val streak = AdbShell.observeAdbd()
                val look = SafeLine.of(
                    if (confirming) KeepAliveLines.EC_LOOK_CONFIRMING else KeepAliveLines.EC_LOOK,
                    Arg.line(KeepAliveJoinWords.trigger(trigger)), Arg.code(state), Arg.count(streak.checks), Arg.ms(streak.stoppedForMs),
                )
                AppLogger.i(TAG, "keep-alive: ${look.render()}")
                if (state != AdbdState.STOPPED) return@runCatching
                TransportTimeline.event(applicationContext, look)
                // While Android's refusal of Wireless debugging stands on this network, an early check must not write it on either.
                if (!usesAdb()) return@runCatching
                val refusalStands = refusalLatch.blocks(WifiIdentity.of(applicationContext), linkChanges.generation)
                if (refusalStands) TransportTimeline.event(applicationContext, SafeLine.of(KeepAliveLines.EC_REFUSAL_STANDS, Arg.line(KeepAliveJoinWords.trigger(trigger))))
                val revival = AdbShell.reviveAdbdIfStopped(
                    applicationContext, "early check (${trigger.label})",
                    mayEnable = AdbdEarlyCheckPolicy.mayEnableWirelessDebugging(usesAdb(), refusalStands),
                )
                TransportTimeline.event(applicationContext, SafeLine.of(KeepAliveLines.EC_REVIVAL, Arg.line(KeepAliveJoinWords.trigger(trigger)), Arg.code(revival)))
                if (!confirming && AdbdEarlyCheckPolicy.needsConfirmingLook(state, streak)) {
                    pendingConfirmTrigger = trigger
                    watchdogHandler.removeCallbacks(earlyConfirmRunnable)
                    watchdogHandler.postDelayed(earlyConfirmRunnable, AdbdEarlyCheckPolicy.CONFIRM_DELAY_MS)
                }
            }.onFailure { AppLogger.w(TAG, "keep-alive: early adbd check (${trigger.label}) failed: ${it.javaClass.simpleName}: ${it.message}") }
            // The keep-alive's own relaunch (the one launch path the keep-alive has; one recorder host), forced like a confirmed death.
            if (relaunch != AdbdEarlyCheckPolicy.Relaunch.NONE) {
                val force = relaunch == AdbdEarlyCheckPolicy.Relaunch.FORCED
                watchdogHandler.post { if (!serviceDestroyed) maybeRewarm(force = force) }
            }
        }.apply { isDaemon = true; name = "cv-early-adbd-check" }.start()
    }

    /**
     * G04-E (#124): only a ring looks at adbd in "only during calls"; a screen-on or a join must not revive or switch anything between calls.
     * Said once (the skip line); the keep-alive's other checks (the tick, the relaunch) stand down on their own through [DuringCallsWd.relaunchVerdict].
     */
    private fun duringCallsStandsDown(trigger: AdbdEarlyCheckTrigger): Boolean {
        if (trigger == AdbdEarlyCheckTrigger.RINGING || !DuringCallsWd.isActive(applicationContext)) return false
        timelineSkip(SkipReason.ArmedForCalls)
        return true
    }

    /** What one early look starts from: the bounded ping's answer, the recording switch, and whether a dead recorder is relaunched now. */
    private class EarlyLookFacts(val recorderAlive: Boolean, val recordingOff: Boolean, val relaunch: AdbdEarlyCheckPolicy.Relaunch)

    /**
     * The ping is bounded (1.5 s, §2.4): a hung recorder is a failed ping, said in the always-on log, never a stuck check. #411: a recorder
     * that does not answer at SCREEN_ON or RINGING is relaunched now, after the look (one revival at a time). On the early check's thread.
     */
    private fun earlyLookFacts(trigger: AdbdEarlyCheckTrigger, confirming: Boolean): EarlyLookFacts {
        val ping: RecorderReach.Ping = RecorderReach.ping()
        // Round 4: a timeout says its bound, so it never reads like DEAD or NO_BINDER.
        val boundMs: Long = RecorderReach.PING_CAP_MS
        if (!ping.alive) TransportTimeline.event(
            applicationContext,
            if (ping == RecorderReach.Ping.TIMED_OUT) SafeLine.of(KeepAliveLines.EC_PING_TIMED_OUT, Arg.code(trigger), Arg.code(ping), Arg.ms(boundMs))
            else SafeLine.of(KeepAliveLines.EC_PING, Arg.code(trigger), Arg.code(ping)),
        )
        val recordingOff = AppPreferences(applicationContext).getRecordingState() == RecordingState.STOPPED
        val relaunch = AdbdEarlyCheckPolicy.relaunchFor(trigger, ping, confirming, recordingOff)
        when {
            relaunch == AdbdEarlyCheckPolicy.Relaunch.FORCED -> TransportTimeline.event(applicationContext, SafeLine.of(KeepAliveLines.EC_RELAUNCH_FORCED, Arg.code(trigger), Arg.code(ping)))
            relaunch == AdbdEarlyCheckPolicy.Relaunch.NORMAL -> TransportTimeline.event(applicationContext, SafeLine.of(KeepAliveLines.EC_RELAUNCH_NORMAL, Arg.code(trigger), Arg.code(ping)))
            !ping.alive && !confirming && AdbdEarlyCheckPolicy.relaunchesAtOnce(trigger) && !recordingOff ->
                TransportTimeline.event(applicationContext, SafeLine.of(KeepAliveLines.EC_NOT_RELAUNCHING, Arg.code(trigger), Arg.code(ping)))
        }
        return EarlyLookFacts(ping.alive, recordingOff, relaunch)
    }

    /**
     * The health probe of the Shizuku recorder host (BabApps N2-103, W3-G05 §14.6): on the worker, never at call start, never on Home.
     * A retire is followed by exactly one rebind of this service's own ([maybeRewarm], un-forced, so [rewarmGate] paces it).
     */
    private fun probeShizukuHost(alive: Boolean) {
        val host = RecorderConnection.service
        if (host == null || !probeTick.tryBegin(alive, usesAdb(), hasHost = true)) return
        val posted = hostProbeThread.post {
            probeTick.run(ShizukuProbeEnv(applicationContext, rewarm = ::rebindAfterRetire), host)
        }
        if (!posted) probeTick.abandon()
    }

    /**
     * The retire's one rebind, handed to the watchdog thread. Whether it started is told (always on) when it did not: the gate, Shizuku's
     * status and a destroyed service each refuse silently, and the death hook has already skipped its own relaunch for this retire.
     */
    private fun rebindAfterRetire() {
        val posted = watchdogHandler.post {
            com.baba.callvault.server.RetireRebind.run { force ->
                when {
                    serviceDestroyed -> com.baba.callvault.server.RebindStart.SERVICE_DESTROYED
                    usesAdb() -> com.baba.callvault.server.RebindStart.MODE_CHANGED
                    else -> rebindShizuku(force)
                }
            }
        }
        if (!posted) com.baba.callvault.server.RetireRebind.reportNotStarted(com.baba.callvault.server.RebindStart.SERVICE_DESTROYED)
    }

    /** The elapsed-realtime moment of the last screen on/off broadcast, for the death-streak line's "screen changed within 2 s" fact. */
    @Volatile private var lastScreenChangeAtMs: Long = Long.MIN_VALUE / 2

    /** Tells [DeathStreakLine] about a death; its one line per streak goes to the always-on timeline. Never throws into the death hook. */
    private fun noteDeathForStreak(diedAtMs: Long) {
        runCatching {
            DeathStreakLine.shared.onDeath(diedAtMs) {
                DeathStreakLine.Facts(
                    releaseDecision = AdbShell.lastReleaseDecisionLine,
                    usbDefault = UsbDefaultConfig.cached(applicationContext),
                    screen = when {
                        !usesAdb() -> DeathStreakLine.ScreenFact.NOT_TRACKED // this receiver watches the screen only in the built-in mode
                        diedAtMs - lastScreenChangeAtMs in 0..DeathStreakLine.SCREEN_WITHIN_MS -> DeathStreakLine.ScreenFact.CHANGED
                        else -> DeathStreakLine.ScreenFact.STEADY
                    },
                )
            }?.let { TransportTimeline.event(applicationContext, it) }
        }.onFailure { AppLogger.w(TAG, "keep-alive: could not write the death-streak line: ${it.javaClass.simpleName}") }
    }

    private fun onDaemonDiedImmediate() {
        // Read now, on the death's own thread: the binder this death is about, before anything else is dropped (G05-D §16.1).
        val droppedBinder = RecorderConnection.lastDroppedBinder
        val diedAtMs = SystemClock.elapsedRealtime()
        watchdogHandler.post {
            val action = com.baba.callvault.server.ShizukuHostProbe.shared.onRecorderDeath(usesAdb(), droppedBinder, diedAtMs)
            AppLogger.i(TAG, "keep-alive: binder-death signal — ${RecorderLogMarkers.RELAUNCH} immediately")
            // In every mode, and always on: what the phone says about adbd and the USB gadget right now (GH #89).
            runCatching { TransportTimeline.recorderDied(applicationContext, SafeLine.of(AdbLines.DEATH_LABEL_DIED)) }
                .onFailure { AppLogger.w(TAG, "keep-alive: could not write the death line: ${it.message}") }
            downPeriodLogged.shouldWrite(down = true) // the tick must not repeat this period's line
            // The probe's own retire is not "this phone stopped the recorder" (§15.3): the decision, and the death counts, are the probe's.
            if (usesAdb()) {
                TransportTimeline.event(applicationContext, SafeLine.of(KeepAliveLines.TL_RECORDER_DIED))
                timelineSnapshot(false, SnapshotWhy.DEATH)
            }
            lastReady = false
            updateNotification(false)
            // G06-D (#366): a streak of short-lived recorders is named once (the relaunch below is unchanged and never paced). The probe's own
            // retire is ours, not a death the phone caused.
            if (action != com.baba.callvault.server.DeathAction.OWN_RETIRE_REBINDS) noteDeathForStreak(diedAtMs)
            // A death with adbd stopped behind it: look now and again shortly, so the revival does not wait for ticks (audit #4).
            requestEarlyAdbdCheck(AdbdEarlyCheckTrigger.RECORDER_DIED)
            downStreak = DOWN_STREAK_THRESHOLD // death confirmed — no debounce needed
            // Confirmed death (linkToDeath) is authoritative — relaunch NOW, bypassing the throttle.
            // The throttle exists to avoid HAMMERING a failed relaunch, NOT to delay a genuine recovery:
            // on OnePlus the daemon dies on every screen transition, so a death shortly after a prior
            // relaunch was being throttled — the cause of a long "starting up" window a call would race.
            if (action == com.baba.callvault.server.DeathAction.OWN_RETIRE_REBINDS) {
                // The retire binds its own replacement once (after its teardown); a second, forced relaunch here would be two (§16.1).
                com.baba.callvault.utils.SetupLog.i(
                    com.baba.callvault.utils.SetupTag.RECORDER_BACKEND,
                    SafeLine.of(com.baba.callvault.utils.safelog.templates.SetupLines.PROBE_DEATH_OWN_RETIRE),
                )
                return@post
            }
            maybeRewarm(force = true)
        }
    }

    /**
     * Reads the Default USB Configuration on a background thread, if it was never successfully read.
     *
     * No-op once a value is known, so this is one read per install in the normal case. The notification
     * is refreshed afterwards because the answer may be what decides whether it carries a warning.
     */
    private fun readUsbDefaultIfStillUnknown() {
        Thread {
            val mode = runCatching { UsbDefaultConfig.readIfUnknown(applicationContext) }
                .onFailure { AppLogger.d(TAG, "keep-alive: USB-default read failed: ${it.message}") }
                .getOrNull() ?: return@Thread
            AppLogger.i(TAG, "keep-alive: Default USB Configuration resolved to $mode")
            postToMain { updateNotification(isDaemonAlive()) }
        }.apply { isDaemon = true; name = "cv-usbdefault-calm" }.start()
    }

    /**
     * Relaunch the daemon if it's down. [force] (a confirmed binder-death) bypasses the throttle so a
     * genuine recovery isn't delayed; the un-forced watchdog path still throttles to avoid hammering a
     * relaunch that keeps failing. Loopback records off-Wi-Fi, so only the non-offline (Wireless
     * Debugging) relaunch path requires Wi-Fi. When the daemon is already connected the [watchdog] never
     * calls this, so an active recording is implicitly skipped and never churned.
     */
    private fun maybeRewarm(force: Boolean = false) {
        if (!usesAdb()) {
            rebindShizuku(force)
            return
        }
        // G04-E (#124): "only during calls" starts the recorder with a call, so between calls a down recorder is normal: no relaunch, forced
        // or not (a death after our own release must not switch the switch back on). The ring's relaunch comes while the call is up.
        if (DuringCallsWd.relaunchVerdict(applicationContext) == DuringCallsWdPolicy.Relaunch.STAND_DOWN) {
            timelineSkip(SkipReason.ArmedForCalls)
            updateNotification(false)
            return
        }
        // A recording on the local ADB fallback rides the very connection a relaunch drops or reconfigures (review C89).
        if (LocalFallbackLease.shared.expireIfStale()) {
            val line = SafeLine.of(KeepAliveLines.TL_LEASE_EXPIRED, Arg.count((LocalFallbackLease.MAX_HOLD_MS / 60_000).toInt()))
            AppLogger.w(TAG, line.render())
            runCatching { UsbDebuggingEvents.record(applicationContext, line) }
        }
        if (LocalFallbackLease.shared.active) {
            timelineSkip(SkipReason.LocalFallbackBusy)
            return
        }
        // A switch change or confirmed death is new evidence: earn the open-port path a fresh set of tries.
        if (force) openPortFailures.reset()
        val offline = runCatching { AppPreferences(this).isOfflineRecordingEnabled() }.getOrDefault(false)
        // Every network, not the default one: a Wi-Fi without internet while mobile data is up is still Wi-Fi (review C34).
        if (!RewarmDecisions.wifiAllowsRelaunch(offline, WifiState.of(this))) {
            timelineSkip(SkipReason.NoWifiOffWifiOff)
            return // the WD relaunch path needs Wi-Fi; loopback doesn't
        }
        // Nothing to try while recovery is known to be impossible — the user turned the only way in off, or
        // USB debugging is off with no Wi-Fi. Seen on the emulator: the launcher retried every 12 s, logging a
        // refusal each time, for as long as the switch stayed off. The switch observer comes back here the
        // moment either switch changes, and the watchdog still ticks for Wi-Fi returning.
        val known = ReadinessNoticeText.current(this, ready = false)
        if (known == ReadinessNotice.NEEDS_WIFI || known == ReadinessNotice.AUTO_BLOCKER) {
            timelineSkip(SkipReason.RecoveryImpossible(known))
            updateNotification(false)
            return
        }
        // A run of "Wireless debugging publishes no connect service" slows the loop; a forced relaunch (a binder
        // death, the user's own switch) and anything that changes the answer (Wi-Fi, the switch) do not wait.
        if (!force) {
            val verdict = ConnectServiceBackoff.shared.check(SystemClock.elapsedRealtime())
            if (!verdict.allowed) {
                timelineSkip(SkipReason.BackingOff(verdict.streak))
                return
            }
        }
        // WD_OFF_BY_USER is only "impossible" when adbd's already-open tcp port does not answer either (review C34
        // retest, OP9: stood down 4+ min with :5555 open). The probe is a network call, so it runs in the thread below.
        // Checked AFTER the Wi-Fi guard so a relaunch we never attempt does not consume the throttle.
        if (!rewarmGate.tryEnter(SystemClock.elapsedRealtime(), force)) return
        Thread {
            var probeResult: PairingProbe.Result? = null
            rewarmGate.leavingAfter {
            recoverInterruptedToggle(RecoverWhy.RELAUNCH)
            val noServiceStreak = ConnectServiceBackoff.shared.streak()
            if (noServiceStreak > ConnectServiceBackoff.DEFAULT_FREE_ATTEMPTS) {
                journal(SafeLine.of(KeepAliveLines.BO_RETRY_AFTER, Arg.count(noServiceStreak)))
            }
            AppLogger.i(TAG, "keep-alive: daemon down — ${RecorderLogMarkers.RELAUNCH} (force=$force offline=$offline)")
            // Restore a usable endpoint FIRST, explicitly. The connect path only rediscovers a missing
            // one after ~12 s of failing loopback probes, so doing it here is the difference between
            // recovering in seconds and sitting on "starting up" indefinitely — which is what happened
            // on a OnePlus 12 after USB debugging was switched off: twenty minutes down, and it only
            // came back when the app was opened by hand.
            //
            // What counts as "usable" is [DaemonRecoveryPolicy]'s job, and getting it wrong cost a
            // silent multi-hour outage on 2026-08-18 — see that class. In short: USB debugging being
            // enabled is NOT a transport this app can dial, and an attempt that keeps timing out must
            // be escalated rather than repeated.
            // A switch that reads on is not proof adbd is up: turning USB debugging off stops it while Wireless
            // debugging still reads on, and every attempt below would then dial nothing. Catches the case
            // the switch observer missed — the service was not running when it happened, or it rebooted.
            val plan = RewarmDecisions.relaunchPlan(known, openPortFailures.count, pairingProbeDue = pairingProbe.due(SystemClock.elapsedRealtime())) { probeOpenPort() }
            if (plan == RewarmDecisions.RelaunchPlan.STAND_DOWN) {
                timelineSkip(SkipReason.RecoveryImpossible(known, openPortFailures.count))
                watchdogHandler.post { updateNotification(false) }
                return@leavingAfter
            }
            // Android refused Wireless debugging on this network and nothing has changed since: the relaunch still runs, but
            // switch-free (no write in either direction, no cycle), so it can use an open port or an already-on switch without
            // flipping the setting for nothing (audit #14, C130). A call start still tries on its own path.
            var latchedNoWrite = false
            if (plan == RewarmDecisions.RelaunchPlan.NORMAL && !offline) {
                val identity = WifiIdentity.of(applicationContext)
                val generation = linkChanges.generation
                if (refusalLatch.blocks(identity, generation)) {
                    latchedNoWrite = true
                    timelineSkip(SkipReason.RefusalStands)
                } else if (refusalLatch.clear()) {
                    val line = SafeLine.of(KeepAliveLines.TL_NETWORK_CHANGED)
                    AppLogger.i(TAG, line.render())
                    runCatching { TransportTimeline.event(applicationContext, line) }
                }
            }
            // Via the open port the switch is never touched: no adbd revive, no Wireless debugging enable, just connect.
            val viaOpenPort = plan == RewarmDecisions.RelaunchPlan.VIA_OPEN_PORT
            if (plan == RewarmDecisions.RelaunchPlan.PROBE_PAIRING) {
                // Not a recorder launch (review C130 fix round): one short, cancellable Wireless-debugging connect, so it
                // never joins or leads a bring-up and a call that starts meanwhile cancels it and goes its own way.
                probeResult = runPairingProbe()
                return@leavingAfter
            }
            val switchFree = viaOpenPort || latchedNoWrite
            if (viaOpenPort) AppLogger.i(TAG, "keep-alive: Wireless debugging is off by the user's choice but adbd answers on an open tcp port — relaunching through it (earlier failures in a row: ${openPortFailures.count})")
            if (!adbStillAllowed(AdbStep.REVIVE_ADBD)) return@leavingAfter
            if (!switchFree) runCatching { AdbShell.reviveAdbdIfStopped(applicationContext, "keep-alive relaunch", mayEnable = usesAdb()) }
                .onFailure { AppLogger.w(TAG, "keep-alive: could not check adbd: ${it.message}") }
            if (!switchFree) when (
                recoveryPolicy.nextStep(
                    wirelessDebuggingEnabled = AdbShell.isWirelessDebuggingEnabled(applicationContext),
                    usbDebuggingEnabled = AdbShell.isUsbDebuggingEnabled(applicationContext),
                    loopbackArmed = AdbShell.isLoopbackArmed(applicationContext),
                )
            ) {
                RecoveryStep.RESTORE_WIRELESS_DEBUGGING -> {
                    AppLogger.w(TAG, "keep-alive: no TCP endpoint to dial — switching Wireless debugging back on")
                    // Let the switch observer attribute the change first. Measured on the OP9 without this:
                    // the user tapped Wireless debugging off and this switched it back on 50 ms later, before
                    // anything had recorded that it was the user's tap. The gate reads that record.
                    Thread.sleep(RESTORE_SETTLE_MS)
                    if (!adbStillAllowed(AdbStep.REENABLE_WIRELESS_DEBUGGING)) { rewarmGate.leave(); return@leavingAfter }
                    runCatching { AdbShell.enableWirelessDebugging(applicationContext) }
                        .onFailure { AppLogger.w(TAG, "keep-alive: could not re-enable Wireless debugging: ${it.message}") }
                }

                RecoveryStep.REBUILD_CONNECTION -> {
                    // The endpoint looks fine and attempts still time out, so stop trusting it: drop the
                    // connection outright, and make sure Wireless debugging is on so there is a second
                    // endpoint to reach even if the loopback one is the wedged half. Manually enabling
                    // Wireless debugging is exactly what un-wedged the 2026-08-18 device.
                    AppLogger.w(TAG, "keep-alive: relaunch keeps timing out — ${RecorderLogMarkers.ADB_REBUILD}")
                    if (!adbStillAllowed(AdbStep.REBUILD_CONNECTION)) { rewarmGate.leave(); return@leavingAfter }
                    runCatching { AdbShell.dropConnection(applicationContext) }
                        .onFailure { AppLogger.w(TAG, "keep-alive: could not drop the ADB connection: ${it.message}") }
                    if (!adbStillAllowed(AdbStep.REENABLE_WIRELESS_DEBUGGING)) { rewarmGate.leave(); return@leavingAfter }
                    runCatching { AdbShell.enableWirelessDebugging(applicationContext) }
                        .onFailure { AppLogger.w(TAG, "keep-alive: could not re-enable Wireless debugging: ${it.message}") }
                }

                RecoveryStep.CONNECT -> Unit
            }
            val startedAt = SystemClock.elapsedRealtime()
            val attemptRefused = java.util.concurrent.atomic.AtomicBoolean(false)
            // The join toggle is the last step of an un-forced relaunch, inside this slot, and only when the join was
            // seen before this relaunch began and it ended with "no connect service" (BabApps item 143, review H1).
            val joinAtStart = WifiJoinRecoveryPolicy.shared.current()
            val sawNoService = java.util.concurrent.atomic.AtomicBoolean(false)
            val outcome = try {
                launchDaemonBounded(noWirelessDebuggingEnable = switchFree, refused = attemptRefused, noService = sawNoService).also { launched ->
                    // Only a launch that FAILED (a timed-out worker may still be connecting) and only a "no connect service"
                    // seen on this launch's own thread (not another caller on the shared back-off): review R2.
                    if (WifiJoinRecoveryPolicy.mayToggleAfterLaunch(failed = launched == LaunchOutcome.FAILED, timedOut = launched == LaunchOutcome.TIMED_OUT) &&
                        !force && !viaOpenPort
                    ) {
                        runCatching { joinToggleStep(joinAtStart, sawNoService.get()) }
                            .onFailure { journal(SafeLine.of(KeepAliveLines.WJ_STEP_FAILED, Arg.seq(joinAtStart), Arg.cls(it))) }
                    }
                }
            } finally {
                // ALWAYS release, even if the bounded launch threw. The gate expiring is the safety net;
                // this is the normal path, and leaving it to the net would cost a whole stuck window.
                rewarmGate.leave()
            }
            val ok = outcome == LaunchOutcome.CONNECTED
            if (!ok && !viaOpenPort && attemptRefused.get()) {
                refusalLatch.onRefused(WifiIdentity.of(applicationContext), linkChanges.generation)
                val line = SafeLine.of(KeepAliveLines.TL_REFUSED_NOT_RETRYING)
                AppLogger.w(TAG, line.render())
                runCatching { TransportTimeline.event(applicationContext, line) }
            }
            TransportTimeline.event(
                applicationContext,
                SafeLine.of(KeepAliveLines.TL_RELAUNCH_OUTCOME, Arg.flag(force), Arg.flag(offline), Arg.code(outcome), Arg.ms(SystemClock.elapsedRealtime() - startedAt)),
            )
            timelineSnapshot(ok, SnapshotWhy.RELAUNCH)
            // Feed the outcome back so a run of failures escalates instead of repeating unchanged. This comes
            // BEFORE the rescue below on purpose: on 2026-09-14 the rescue itself blocked, this line was never
            // reached, and six hours of relaunches never once escalated or told the user.
            if (ok) recoveryPolicy.onAttemptSucceeded() else recoveryPolicy.onAttemptFailed()
            if (ok) { openPortFailures.reset(); refusalLatch.clear() }
            else if (viaOpenPort) {
                val n = openPortFailures.recordFailure()
                AppLogger.w(TAG, "keep-alive: relaunch through the open tcp port failed ($outcome), $n in a row; stands down at ${RewarmDecisions.MAX_OPEN_PORT_FAILURES}")
            }
            if (outcome == LaunchOutcome.TIMED_OUT && adbStillAllowed(AdbStep.DROP_TIMED_OUT_CONNECTION)) AdbShell.dropConnection(applicationContext)
            // Flip the notification to "ready" the INSTANT the relaunch succeeds — don't wait for the next
            // 60s watchdog tick. Without this the daemon reconnects in seconds but the user would still see
            // "starting up" for up to a minute (a perceived-but-false slow recovery).
            if (ok) watchdogHandler.post { lastReady = true; updateNotification(true) }
            }
            // After the slot is released: the throttle that slot just started would refuse an unforced request, and the
            // recorder would then wait for a later tick. Forced, it still goes through maybeRewarm's readiness and single-flight
            // guards; maybeRewarm has no call check of its own — during a call the launcher protects the recording (a connected
            // recorder returns at once, a recording daemon is left alone), as on every tick (review C130 fix round).
            if (probeResult?.let { RewarmDecisions.forceRelaunchAfterProbe(it) } == true) {
                AppLogger.i(TAG, "keep-alive: the pairing probe connected — asking for the recorder relaunch now (not waiting for a tick)")
                watchdogHandler.post { maybeRewarm(force = true) }
            }
        }.apply { isDaemon = true; name = "cv-keepalive-rewarm" }.start()
    }

    /** Asks adbd's already-open tcp port; never throws, and says why when it is not usable (not paired / closed / threw). */
    private fun probeOpenPort(): Boolean {
        if (!AppPreferences(applicationContext).isAdbPaired()) {
            AppLogger.w(TAG, "keep-alive: no open-port relaunch: CallVault's key has not been accepted by adbd yet (not paired)")
            return false
        }
        val reachable = runCatching { AdbShell.isAdbdTcpPortReachable(applicationContext) }
            .onFailure { AppLogger.w(TAG, "keep-alive: open-port probe threw: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrDefault(false)
        if (!reachable) AppLogger.w(TAG, "keep-alive: no open-port relaunch: no adb tcp port answers on loopback")
        return reachable
    }

    /**
     * The lost-pairing probe (review C130): one connect that never writes Wireless debugging and never uses a route that can
     * show "Allow USB debugging?". Bounded by [PairingProbe.MAX_RUN_MS]; a call's bring-up cancels it through
     * [PairingProbeGate]. A success clears the loss, and the next relaunch (asked for at once) brings the recorder up.
     */
    private fun runPairingProbe(): PairingProbe.Result? {
        val gate = PairingProbeGate.shared
        if (!gate.tryStart()) {
            AppLogger.i(TAG, "keep-alive: pairing probe skipped: another probe is still running")
            return null
        }
        pairingProbe.markTried(SystemClock.elapsedRealtime())
        AppLogger.i(TAG, "keep-alive: pairing is believed lost — one probe connect that does not touch Wireless debugging (at most ${PairingProbe.MAX_RUN_MS} ms; next one no sooner than ${PairingProbeSchedule.MIN_SPACING_MS / 60_000} min, at most every ${PairingProbeSchedule.INTERVAL_MS / 60_000} min)")
        val result = try {
            PairingProbe.run(
                isCancelled = gate::isCancelled,
                connect = { AdbShell.probePairing(applicationContext, PairingProbe.CONNECT_BUDGET_MS, gate::isCancelled) },
                onConnected = { },
            )
        } finally {
            gate.finish()
        }
        val probeWords = when (result) {
            PairingProbe.Result.CONNECTED -> KeepAliveLines.PP_CONNECTED
            PairingProbe.Result.REFUSED -> KeepAliveLines.PP_REFUSED
            PairingProbe.Result.BUSY -> KeepAliveLines.PP_BUSY
            PairingProbe.Result.CANCELLED_BEFORE_CONNECT, PairingProbe.Result.CANCELLED_AFTER_CONNECT -> KeepAliveLines.PP_CANCELLED
        }
        val probeLine = SafeLine.of(probeWords, Arg.code(result))
        AppLogger.i(TAG, probeLine.render())
        TransportTimeline.event(applicationContext, probeLine)
        return result
    }

    /**
     * Runs [RecorderServerLauncher.ensureServerRunning] under a hard time bound, so this service can
     * never be left waiting on it forever.
     *
     * `ensureServerRunning` takes `AdbShell.heavyAdbLock` and then `AdbShell.ensureConnected`,
     * which is unbounded: on a `CLOSE_WAIT` socket it blocks with no timeout. On 2026-07-30 that cost a
     * device ~21 hours of silently missed recordings — one hung call latched the old `rewarming` flag
     * and the watchdog never relaunched again.
     *
     * On timeout the worker is abandoned (it is a daemon thread), its stack goes to the log, and the caller
     * — after recording the failure — drops the ADB connection, which unblocks its read so it can die and
     * release the lock. Without that drop the abandoned thread keeps
     * `heavyAdbLock` and every later attempt piles up behind it — bounded, but never succeeding.
     */
    private fun launchDaemonBounded(
        noWirelessDebuggingEnable: Boolean = false,
        refused: java.util.concurrent.atomic.AtomicBoolean? = null,
        noService: java.util.concurrent.atomic.AtomicBoolean? = null,
    ): LaunchOutcome {
        val ok = java.util.concurrent.atomic.AtomicBoolean(false)
        val worker = Thread {
            ok.set(
                runCatching {
                    // The flag is thread-scoped, so it is set on the thread that actually launches.
                    val run = {
                        if (noWirelessDebuggingEnable) AdbShell.withoutEnablingWirelessDebugging { RecorderBackend.ensureRunning(applicationContext) }
                        else RecorderBackend.ensureRunning(applicationContext)
                    }
                    // Only a refusal seen on this launch thread is ours; the flag is set by the connect path (audit #14).
                    val noted = if (noService != null) ({ com.baba.callvault.integrations.adb.NoServiceCapture.around(noService, run) }) else run
                    if (refused != null) com.baba.callvault.integrations.adb.RefusalCapture.around(refused, noted) else noted()
                }
                    .onFailure { AppLogger.w(TAG, "keep-alive relaunch failed: ${it.message}") }
                    .getOrDefault(false)
            )
        }.apply { isDaemon = true; name = "cv-keepalive-launch" }
        worker.start()
        // W3-G06 §2.6 (NH4): the 45 s bound counts from the launch's last step boundary, not from its start. Joined in 1 s slices;
        // a launch still crossing boundaries is never cut, one quiet for 45 s is (e97665fb9's wedge cure, unchanged).
        val startedAt = com.baba.callvault.server.LaunchProgress.clock()
        while (worker.isAlive && !com.baba.callvault.server.LaunchProgress.wedged(startedAt, LAUNCH_BUDGET_MS)) {
            runCatching { worker.join(LAUNCH_PROGRESS_SLICE_MS) }
        }
        if (worker.isAlive) {
            journal(SafeLine.of(KeepAliveLines.TL_NO_STEP_BOUNDARY, Arg.seconds(LAUNCH_BUDGET_MS / 1000), Arg.line(com.baba.callvault.server.LaunchProgress.lastStepLine)))
            AppLogger.w(
                TAG,
                "keep-alive: relaunch made no progress for ${LAUNCH_BUDGET_MS}ms — abandoning it and " +
                    "dropping the ADB connection so it can unwind and free the lock. It is parked at:\n" +
                    worker.stackTrace.take(STACK_FRAMES_LOGGED).joinToString("\n") { "    at $it" },
            )
            return LaunchOutcome.TIMED_OUT
        }
        return if (ok.get()) LaunchOutcome.CONNECTED else LaunchOutcome.FAILED
    }

    /**
     * Shizuku mode's whole recovery: ask Shizuku for the user service again. No Wi-Fi check (Shizuku
     * needs none once running), no adbd, no Wireless debugging, and no ADB connection to drop — none of
     * that is ours to touch in this mode. A Shizuku that is not running simply fails, and the
     * "start Shizuku" notice already covers that.
     */
    private fun rebindShizuku(force: Boolean): com.baba.callvault.server.RebindStart {
        // This runs on the watchdog handler, the MAIN looper: nothing here may touch a Shizuku binder (BabApps #506). The gate is claimed
        // here (it is cheap and decides GATE_REFUSED for the retire's forced second try); the status is read in the worker below, and a
        // Shizuku that is not READY gives the claim back unused, so the throttle is not spent and the next tick tries again.
        if (!rewarmGate.tryEnter(SystemClock.elapsedRealtime(), force)) return com.baba.callvault.server.RebindStart.GATE_REFUSED
        Thread {
            // Shizuku not running (after a reboot, before the user starts it): asking again every 20 s only fills the log
            // and spends battery. The status notice and R1 alert already say so; resume the moment it is READY.
            val takenAt = SystemClock.elapsedRealtime() // dated before the read (G07-B r2 L4)
            val status = runCatching { RecorderBackend.shizukuStatus(applicationContext) }.getOrNull()
            // NOT_ANSWERING is unknown: it names no cause in the cache and starts nothing.
            status?.takeIf { it != ShizukuStatus.NOT_ANSWERING }?.let { com.baba.callvault.server.ShizukuStatusCache.record(it, takenAt) }
            if (status != null && status != ShizukuStatus.READY) {
                rewarmGate.leaveUnused()
                if (status != lastShizukuSkipStatus) {
                    lastShizukuSkipStatus = status
                    AppLogger.i(TAG, "keep-alive (Shizuku): not asking for the recorder while Shizuku is $status")
                }
                // Told always-on, never silent: the retire's hand-off learns it did not start; the next tick tries again.
                com.baba.callvault.server.RetireRebind.reportNotStarted(com.baba.callvault.server.RebindStart.SHIZUKU_NOT_READY)
                return@Thread
            }
            lastShizukuSkipStatus = null
            AppLogger.i(TAG, "keep-alive (Shizuku): recorder down — asking Shizuku for it again (force=$force)")
            val outcome = try { launchDaemonBounded() } finally { rewarmGate.leave() }
            when {
                outcome == LaunchOutcome.CONNECTED -> shizukuRecovery.onAttemptSucceeded()
                // W3-G05 §14.3: a host of another version is recording the call and was left alone: neither a recovery nor a failed one.
                RecorderBackend.lastShizukuBind == ShizukuBind.SparedRecordingHost -> Unit
                else -> shizukuRecovery.onAttemptFailed()
            }
            if (outcome == LaunchOutcome.CONNECTED) watchdogHandler.post { lastReady = true; updateNotification(true) }
        }.apply { isDaemon = true; name = "cv-keepalive-rebind" }.start()
        return com.baba.callvault.server.RebindStart.STARTED
    }

    /** Re-checks the mode right before an ADB action of a relaunch that began in standalone; logs an abort once, always-on. */
    private fun adbStillAllowed(step: AdbStep): Boolean {
        if (usesAdb()) return true
        val line = SafeLine.of(KeepAliveLines.TL_ABORT_BEFORE_STEP, Arg.line(SafeLine.of(step.template)), Arg.code(AppPreferences(applicationContext).getPrivilegedMode()))
        AppLogger.i(TAG, line.render())
        runCatching { UsbDebuggingEvents.record(applicationContext, line) }
        return false
    }

    @Volatile private var lastShizukuSkipStatus: ShizukuStatus? = null

    private fun usesAdb(): Boolean =
        KeepAlivePolicy.mayUseAdb(AppPreferences(applicationContext).getPrivilegedMode())

    /** How a bounded relaunch ended. A timeout also needs its ADB connection dropped. */
    private enum class LaunchOutcome { CONNECTED, FAILED, TIMED_OUT }

    /** Tells the user CallVault undid their Wireless-debugging change, and why. Dismissible, silent. */

    /** What 4720 last said about the Phone permission; only the tick reads and writes it (main looper). */
    private var phoneOffTold = false

    /**
     * G08-A1 (design W3-G08 §2.2): one cheap read per tick (`checkSelfPermission` and three cached preference values, no binder, no I/O of ours). The
     * notice is rebuilt only when the answer moved; [SetupItemsOff.required] never throws and returns null for anything unreadable, which tells nobody.
     */
    private fun refreshForPhonePermission(alive: Boolean) {
        val off = SetupItemsOff.required(applicationContext) == true
        if (off == phoneOffTold) return
        phoneOffTold = off
        updateNotification(alive)
    }

    private fun updateNotification(ready: Boolean) {
        // The boot path posts "CallVault cannot record right now" and, until 2026-09-19, was also the only
        // thing that ever took it down again — on its own success branch. So a boot that failed left the
        // warning standing for the rest of the uptime, including after the recorder came back, telling a
        // user their phone was broken while it was recording. Cleared here because this is the one place
        // that knows the recorder is up, whoever brought it up.
        if (ready) runCatching { SilentFailureNotifier.clearRecorderUnavailable(applicationContext) }
        // A recorded call owns the notification — posting now would replace Pause, Mark and Stop, the only
        // controls during a call, with "Ready to record calls". The release puts this back afterwards.
        if (SharedStatusNotice.isHeldByRecording) return
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            val next = buildNotification(ready)
            // The same notice, still posted exactly as it would be: posting again only wakes system UI and every
            // notification listener (review R11). Anything else under the id (a recording's, a stale one, none because
            // the user swiped it) is posted over. A read that fails posts, as before.
            val posted = runCatching { manager.activeNotifications.firstOrNull { it.id == NOTIF_ID }?.notification }.getOrNull()
            if (!NoticeKey.shouldPost(posted, next)) return@runCatching
            manager.notify(NOTIF_ID, next)
            logNoticePost(if (posted == null) "nothing was posted under the id" else "content differs from what is posted")
        }
    }

    private val noticePostLog = NoticePostLog()

    /** Names the notice just built; read by [logNoticePost]. */
    @Volatile
    private var lastBuiltNoticeName = "unknown"

    private fun logNoticePost(why: String) {
        noticePostLog.lineIfChanged(lastBuiltNoticeName, why)?.let { AppLogger.i(TAG, it) }
    }

    private fun buildNotification(ready: Boolean): Notification {
        val voipRecording = voipDetector?.isRecording == true
        // Text from the app's language, not only the phone's (BabApps item 123); this service lives for days.
        val loc = LocalizedContext.of(this)
        val notice = ReadinessNoticeText.current(this, ready)
        lastBuiltNoticeName = if (voipRecording) "${notice.name}+VOIP_RECORDING" else notice.name
        // One line when the "tap Allow" notice goes up (and when it comes down), not one per rebuild (BabApps item 143).
        if ((notice == ReadinessNotice.WIFI_UP_ALLOW_PROMPT) != (lastNoticeWasAllowPrompt)) {
            lastNoticeWasAllowPrompt = notice == ReadinessNotice.WIFI_UP_ALLOW_PROMPT
            journal(
                if (lastNoticeWasAllowPrompt) SafeLine.of(KeepAliveLines.NT_ALLOW_SHOWN)
                else SafeLine.of(KeepAliveLines.NT_ALLOW_CLEARED, Arg.code(notice)),
            )
        }
        val baseText = when {
            voipRecording -> loc.getString(R.string.notif_voip_recording_text)
            else -> loc.getString(ReadinessNoticeText.textNow(this, notice))
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(
                when {
                    voipRecording -> loc.getString(R.string.notif_voip_recording_title)
                    else -> loc.getString(ReadinessNoticeText.title(notice))
                },
            )
            .setContentText(baseText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)

        // The Default USB Configuration decides whether a screen transition restarts adbd and kills the
        // daemon, so it is surfaced here — NOT gated on readiness. It used to be, and that made it
        // useless exactly when it mattered: the data mode kills the daemon, the dead daemon reads as
        // not-ready, and not-ready hid the warning. See [UsbDefaultConfig.noticeFor].
        // Both ADB lines (this USB tip and "Wireless debugging has to stay on" below) are about our own ADB
        // daemon. In Shizuku mode Shizuku owns the transport and we never touch the switches (#71: a Shizuku
        // user was told CallVault would switch Wireless debugging off), so neither is shown there.
        val adbAdvice = usesAdb()
        val usbNotice = if (adbAdvice) UsbDefaultConfig.noticeFor(UsbDefaultConfig.cached(this), ready) else UsbNotice.NONE
        // Except when recording is down for a named reason: then that reason is the only thing worth the
        // collapsed line. Measured on the emulator — "USB debugging is off and there's no Wi-Fi" was hidden
        // behind the screen-lock tip, which is about a recording that cannot happen anyway.
        val noticeOwnsLine = notice != ReadinessNotice.READY && notice != ReadinessNotice.STARTING
        // The reason is the whole message; don't let the collapsed line cut it off (it read "Turn it ba…").
        if (noticeOwnsLine) builder.setStyle(NotificationCompat.BigTextStyle().bigText(baseText))
        // USB debugging went off and was not switched back on by itself (the screen was on, or the phone kept
        // switching it off). One tap turns it back on — and on Honor/Huawei also the charge-only ADB option
        // whose absence is what switches it off.
        if (UsbDebuggingActionReceiver.offers(this, notice)) {
            builder.addAction(
                0,
                loc.getString(R.string.notif_action_turn_usb_on),
                UsbDebuggingActionReceiver.pendingIntent(this),
            )
        }
        if (notice == ReadinessNotice.WD_OFF_BY_USER) {
            builder.addAction(
                0,
                loc.getString(R.string.notif_action_turn_wd_on),
                WirelessDebuggingActionReceiver.pendingIntent(this),
            )
        }
        if (usbNotice != UsbNotice.NONE && !noticeOwnsLine) {
            val warning = loc.getString(
                when (usbNotice) {
                    UsbNotice.DATA_MODE_RISK -> R.string.notif_usb_lock_warning
                    else -> R.string.notif_usb_check_unavailable
                },
            )
            builder.setContentText(warning)
                .setStyle(NotificationCompat.BigTextStyle().bigText("$baseText\n$warning"))
            return builder.build()
        }

        // Wireless debugging has to stay on when it is adbd's ONLY transport, because switching it off
        // would stop adbd and take the daemon with it. Say so rather than leaving the user to notice that
        // a debugging switch they did not turn on is staying on — and name the two settings that free it.
        if (adbAdvice && notice == ReadinessNotice.READY && WirelessDebuggingPolicy.mustKeepWirelessDebugging(AdbShell.wirelessDebuggingPlan(this))) {
            val notice = loc.getString(R.string.notif_wd_required)
            builder.setContentText(notice)
                .setStyle(NotificationCompat.BigTextStyle().bigText("$baseText\n$notice"))
        }
        return builder.build()
    }

    override fun onDestroy() {
        isRunning = false
        // Only our own handler is cleared: a newer instance may already have set its own.
        if (RecorderRingPing.handler === ringHandler) RecorderRingPing.handler = null
        DuringCallsWd.postDelayed = null
        DuringCallsWd.onStatusChanged = null
        watchdogHandler.removeCallbacks(duringCallsWork)
        // Nobody else clears the alert once this service is gone (review R1 follow-up).
        runCatching { downAlert.onServiceStopping(RecorderDownAlertRunner.StopCause.SERVICE_DESTROYED) }
        AppPauseWatch.stop()
        unregisterAdbWatchers()
        serviceDestroyed = true
        autoBlockerThread.stop()
        micPrivacyThread.stop()
        downDiagnosisThread.stop()
        hostProbeThread.stop()
        keepAliveIoThread.stop()
        markThread.stop()
        retryThread.stop()
        wdWatch.stop() // quits after the stop record above has been written; nothing restarts it
        runCatching { voipDetector?.destroy() }   // G03-A: its start worker is never created again after this
        watchdogHandler.removeCallbacks(watchdog)
        watchdogHandler.removeCallbacks(healSharedNoticeRunnable)
        RecorderConnection.onDeath = null
        RecorderConnection.onConnected = null
        SharedStatusNotice.onReleased = null
        SharedStatusNotice.foregroundPoster = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        /** How long adbd may take to stop after USB debugging goes off before the off is believed. */
        private const val USB_OFF_SETTLE_MS = 5_000L
        private const val USB_OFF_POLL_MS = 200L
        private const val TAG = RecorderLogMarkers.KEEP_ALIVE_TAG
        internal const val CHANNEL_ID = "recorder_keepalive"

        /**
         * Sent by the "Ask me" prompt's Record button. Handled here because this service owns the
         * [VoipCallDetector] instance that knows a call is up — routing it anywhere else would mean
         * a second component tracking the same call state.
         */
        const val ACTION_VOIP_RECORD_NOW = "com.baba.callvault.VOIP_RECORD_NOW"

        /** Test seam (G07-B, sweep H2): builds the app-call detector in place of the real one. Always null in the app. */
        @Volatile internal var voipDetectorFactoryForTest: ((Context) -> VoipCallDetector)? = null

        /** Stops an app-call recording from its ongoing notification. */
        /** The system's protected USB-state broadcast; a change of USB mode is what stops adbd on stock Android (audit #4). */
        private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"

        const val ACTION_VOIP_STOP = "com.baba.callvault.VOIP_STOP"

        /** Marks the current moment in an app-call recording, from its ongoing notification. */
        const val ACTION_VOIP_FLAG_MOMENT = "com.baba.callvault.VOIP_FLAG_MOMENT"

        /** Pauses an app-call recording from its ongoing notification. */
        const val ACTION_VOIP_PAUSE = "com.baba.callvault.VOIP_PAUSE"

        /** Resumes a paused app-call recording. */
        const val ACTION_VOIP_RESUME = "com.baba.callvault.VOIP_RESUME"

        /**
         * Sent by [com.baba.callvault.services.call.CallSessionManager] when a carrier call is
         * answered. Handled here for the same reason as above: this service owns the detector that
         * knows whether an app-call recording is running. See [VoipTelephonyGate].
         */
        const val ACTION_CARRIER_CALL_STARTED = "com.baba.callvault.CARRIER_CALL_STARTED"

        /**
         * Recovery state for the whole process.
         *
         * Deliberately not a field of the service. The 2026-08-18 wedge survived the app being
         * force-quit and a full reboot, and a failure streak that reset whenever the service restarted
         * would never reach the escalation that ends it. Held here so the streak outlives the instance,
         * and so the UI can ask whether recovery is stuck without binding to the service.
         */
        val stuckRecovery = DaemonRecoveryPolicy()

        /**
         * Whether daemon recovery has been failing repeatedly.
         *
         * Home reads this to say recording is down and why. The original outage was invisible: the app
         * showed nothing at all while recording was dead for hours.
         */
        fun isRecoveryStuck(shizukuMode: Boolean): Boolean = if (shizukuMode) shizukuRecovery.isStuck else stuckRecovery.isStuck

        /**
         * Shizuku mode's own failure streak (design W3-G07 §3.2), fed only by the Shizuku relaunch. Kept apart from [stuckRecovery]:
         * sharing it carried Shizuku failures into built-in mode after a switch and made its first relaunch a rebuild.
         */
        val shizukuRecovery = DaemonRecoveryPolicy()

        /** True between onCreate and onDestroy of the live keep-alive service (a probe, for review N26 / Q53). */
        @Volatile
        var isRunning: Boolean = false
            private set

        /** Low-importance channel for one-off explanations, kept apart from the permanent status note. */
        private const val NOTIF_ID = SharedStatusNotice.ID

            /** After joining a Wi-Fi, before approving it: Android writes its own "Wi-Fi changed" off first. */
        private const val WIFI_JOIN_SETTLE_MS = 4_000L

        /** After the join toggle: the pause before the retry (or the repair of a cut-short toggle), so the relaunch slot is free again. */
        private const val JOIN_RETRY_DELAY_MS = 2_000L

        /** How long after the toggle the outcome is checked and written down (the owner's "after 60 s"). */
        private const val JOIN_CHECK_AFTER_MS = 60_000L

        /** A switch-off this close to a Wi-Fi loss (either order, read again at the recheck) is Android's. */
        private const val WIFI_LOST_WINDOW_MS = 6_000L

        /** Frames of a stuck relaunch's stack written to the log — enough to name the lock it waits on. */
        private const val STACK_FRAMES_LOGGED = 14

        /** How often the watchdog checks the daemon is alive. Cheap (a binder ping). */
        private const val WATCHDOG_INTERVAL_MS = 60_000L

        /** The idle Microphone-toggle reading is refreshed at most this often (BabApps #409). */
        private const val MIC_IDLE_MAX_AGE_MS = 5 * 60 * 1000L

        /** How long after a release the posted notification is checked again. Covers a late system_server post. */
        private const val SHARED_NOTICE_HEAL_DELAY_MS = 1_500L

        /** How long a restore waits for the switch observer to say who turned Wireless debugging off. */
        private const val RESTORE_SETTLE_MS = 1_000L

        /**
         * Minimum gap between UN-FORCED (watchdog) relaunch attempts, so a persistently-failing relaunch
         * isn't hammered. A confirmed binder-death relaunches immediately via `maybeRewarm(force = true)`
         * and ignores this. Kept modest (was 90s — which delayed real recoveries when the daemon died
         * shortly after a prior relaunch, as it does on every OnePlus screen transition).
         */
        private const val REWARM_THROTTLE_MS = 20_000L

        /**
         * Hard bound on one relaunch attempt. `ensureServerRunning` budgets 24 s across three attempts,
         * so this leaves comfortable headroom for a slow-but-healthy launch while still capping a wedged
         * one. Exceeding it means the ADB connection is half-dead, not that the daemon is slow.
         */
        private const val LAUNCH_BUDGET_MS = 45_000L

        /** How often the keep-alive looks at the launch's progress while it waits (§2.6). */
        private const val LAUNCH_PROGRESS_SLICE_MS = 1_000L

        /**
         * Age past which an in-flight relaunch is presumed abandoned and may be superseded. Must exceed
         * [LAUNCH_BUDGET_MS] — otherwise a launch that is merely slow gets a second one racing it — and
         * is the backstop for a bounded attempt that somehow still fails to return. See [RewarmGate].
         */
        private const val REWARM_STUCK_MS = 90_000L

        /** Consecutive down reads before relaunching — debounces a transient binder blip into no action. */
        private const val DOWN_STREAK_THRESHOLD = RewarmDecisions.DOWN_STREAK_THRESHOLD

        private val decisionLog = KeepAliveDecisionLog()

        /** Writes why the keep-alive runs (mode, app-calls flag, role) to the always-on log, once per change. */
        private fun logDecisionIfChanged(context: Context) {
            runCatching {
                val prefs = AppPreferences(context)
                val decisionLine: SafeLine = decisionLog.lineIfChanged(
                    KeepAlivePolicy.decision(prefs.getPrivilegedMode(), prefs.isVoipRecordingEnabled()),
                ) ?: return
                AppLogger.i(TAG, decisionLine.render())
                UsbDebuggingEvents.record(context, decisionLine)
            }.onFailure { AppLogger.w(TAG, "Could not log the keep-alive decision: ${it.message}") }
        }

        /** Which retry started this run (review R3); absent on a normal start. */
        internal const val EXTRA_RETRY_ATTEMPT = "keep_alive_retry_attempt"

        /** Set by the boot receiver: the first watchdog tick need not wait for a second down reading (review C48). */
        internal const val EXTRA_AFTER_BOOT = "keep_alive_after_boot"

        /** Start (or no-op if already running) the persistent keep-alive anchor. Safe to call repeatedly. */
        /** @param fromSwitch the mode switch's own start (W3-G05 §14.5): the only start allowed while a switch holds its lease. */
        fun start(context: Context, fromSwitch: Boolean = false) {
            // A refused start used to leave the keep-alive down with nothing to try again (review R3).
            // A start skipped by a running switch is not a refusal: the switch starts the keep-alive at its end (r2, Kotlin L5).
            if (!startOnce(context, retryAttempt = 0, fromSwitch = fromSwitch) && !leftToSwitch(fromSwitch)) {
                KeepAliveRetry.schedule(context, 1, KeepAliveRetry.Why.START_REFUSED)
            }
        }

        /** [start] for the boot receiver: the first tick relaunches a down recorder at once (review C48). */
        fun startAfterBoot(context: Context) {
            if (!startOnce(context, retryAttempt = 0, afterBoot = true) && !leftToSwitch(fromSwitch = false)) {
                AppLogger.w(TAG, "boot start of the keep-alive refused; the retry does not carry the after-boot flag, so its first tick is debounced as usual")
                KeepAliveRetry.schedule(context, 1, KeepAliveRetry.Why.START_REFUSED)
            }
        }

        /**
         * The start from Application.onCreate: like [start], but a refusal never resets a queued retry chain back to
         * attempt 1 (each retry's own process start would otherwise re-run this and loop for ever).
         */
        fun startAtAppStart(context: Context) {
            KeepAliveStartLog.flushPending(context)
            // Always attempted (BabApps #421): Android also allows starts nothing here can see (a notification action,
            // an exact alarm, an overlay permission). A process woken for a broadcast is refused and logged once; the
            // component that woke it then starts the service with its own exemption and cancels the retry.
            val accepted = startOnce(context, retryAttempt = 0)
            // #362: armed at every main-process start, the refusal included (keeps a pending back-off; nothing when STOPPED).
            KeepAliveBackupAlarm.armAsync(context, KeepAliveBackupAlarm.ArmWhy.APP_START)
            if (!accepted && !leftToSwitch(fromSwitch = false)) {
                // Told within seconds, from outside the keep-alive (G07 §2.1): after the 15 s settle, if it is still down.
                KeepAliveDownNotice.scheduleSettleCheck(context)
                // Not re-queued when a retry was already refused this boot with no exemption at all (N2-124); decided off main.
                KeepAliveStartLog.worker {
                    if (KeepAliveGiveUp.mayQueueChainAtAppStart(context)) KeepAliveRetry.schedule(context, 1, KeepAliveRetry.Why.START_REFUSED_AT_APP_START, fromAppStart = true)
                }
            }
        }

        /**
         * Sweep M1 (round 2, rv-g05b-r1 G-M1): whether this start is left to a running mode switch, which then owes it. The decision
         * rests on ONE local: the first lease read; when it says "switch running" the debt is set and the lease read once more, and
         * that second read is the final word. So every skip has owed first (the switch's end pays it), and a skip whose switch ended
         * in between goes ahead itself instead. A start that read no switch goes ahead whatever a later read says. Also used by the
         * callers after a false [startOnce]: a refusal while a switch now runs is owed to that switch rather than retried.
         */
        internal fun leftToSwitch(fromSwitch: Boolean): Boolean {
            var left = skippedForSwitch(fromSwitch)
            if (left) {
                com.baba.callvault.server.ModeSwitchRunner.oweKeepAliveStart()
                left = skippedForSwitch(fromSwitch)
                // The switch ended in between: this caller goes ahead (or retries), so no stale debt is left for the next switch.
                if (!left) com.baba.callvault.server.ModeSwitchRunner.keepAliveStartPaid()
            }
            return left
        }

        /** Whether a false from [startOnce] was the mode switch's skip, not Android's refusal. */
        internal fun skippedForSwitch(fromSwitch: Boolean): Boolean =
            !fromSwitch && com.baba.callvault.server.ModeSwitchRunner.isSwitchRunning()

        /**
         * One start attempt. False when Android refused the foreground start, or while a mode switch holds its lease (W3-G05 §14.5;
         * tell them apart with [skippedForSwitch]); a switched-off recorder counts as done.
         */
        internal fun startOnce(context: Context, retryAttempt: Int, afterBoot: Boolean = false, fromSwitch: Boolean = false): Boolean {
            // No start while a mode switch holds its lease, except the switch's own (W3-G05 §14.5, §16.2): a keep-alive started
            // mid-switch relaunches the host the switch is tearing down (c9f71cb49). The lease is renewed per phase, so a hung
            // step lets starts through again within its own bound; the switch starts the keep-alive itself at its end.
            // The switch's own start pays any start skipped earlier in it (sweep M1).
            if (fromSwitch) com.baba.callvault.server.ModeSwitchRunner.keepAliveStartPaid()
            if (leftToSwitch(fromSwitch)) {
                val starter = when {
                    afterBoot -> Starter.Boot
                    retryAttempt > 0 -> Starter.Retry(retryAttempt)
                    else -> Starter.Plain
                }
                // Off the main thread (r2, Kotlin L5): a caller here can be main.
                com.baba.callvault.integrations.adb.SwitchLog.line(context, SafeLine.of(KeepAliveLines.SW_SKIPPED, Arg.line(starter.line())))
                return false
            }
            // The user turned recording off — honour it here so EVERY caller (boot, app launch,
            // post-update, Settings) respects it without each having to check. STOPPED survives a reboot:
            // the recorder stays down until the user turns it back on.
            if (AppPreferences(context).getRecordingState() == RecordingState.STOPPED) {
                AppLogger.i(TAG, "Recording is STOPPED by the user: not starting the keep-alive")
                stop(context)
                return true
            }
            // Already up: a queued retry would only wake the app for nothing (BabApps #421).
            if (isRunning) KeepAliveRetry.cancelIfPending(context)
            // Runs in every mode (P1a): in Shizuku mode it is the process anchor + status notice (and the app-call
            // detector when those are on), never our ADB daemon — see [KeepAlivePolicy].
            logDecisionIfChanged(context)
            val outcome = ForegroundStartGuard.attempt {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, DaemonKeepAliveService::class.java).apply {
                        if (retryAttempt > 0) putExtra(EXTRA_RETRY_ATTEMPT, retryAttempt)
                        if (afterBoot) putExtra(EXTRA_AFTER_BOOT, true)
                    },
                )
            }
            if (outcome is ForegroundStartGuard.Outcome.Refused) {
                ForegroundStartGuard.keepAliveStartRefused = true
                AppLogger.w(TAG, "Failed to start keep-alive service: ${outcome.cause.message}")
                KeepAliveStartLog.refused(context, outcome.cause, KeepAliveAppStartGate.exemptNow(context))
                return false
            }
            return true
        }

        /** Stop the keep-alive anchor (e.g. if the user disables persistence). */
        fun stop(context: Context) {
            // Clear the relaunch hook FIRST, and synchronously.
            //
            // `stopService` only *asks*; the service keeps running until the framework delivers
            // onDestroy, and that is where the hook used to be cleared. In the window between the two, a
            // binder death still triggers an immediate relaunch — and a mode switch produces exactly
            // that death, on purpose, one line later.
            //
            // Measured on the OP9 switching into Shizuku mode: the death signal fired at 11:46:49.893,
            // 46 ms BEFORE "Privileged mode is now SHIZUKU", the keep-alive relaunched our ADB daemon,
            // and that daemon's killStaleRecorders then killed the Shizuku service that had just
            // started. The phone settled in Shizuku mode being served by our own ADB daemon — a wrong
            // host, silently, with every layer reporting success.
            RecorderConnection.onDeath = null
            // A retry queued earlier must not bring back a keep-alive that was stopped on purpose (review R3).
            runCatching { KeepAliveRetry.cancel(context) }
            // Stopped on purpose: the down notice goes with it (G07 §2.1).
            val app = context.applicationContext ?: context
            KeepAliveStartLog.worker { KeepAliveDownNotice.clear(app) }
            // The backup alarm is cancelled here only, never by onDestroy (#362).
            KeepAliveBackupAlarm.cancelAsync(app)
            runCatching { context.stopService(Intent(context, DaemonKeepAliveService::class.java)) }
        }
    }
}
