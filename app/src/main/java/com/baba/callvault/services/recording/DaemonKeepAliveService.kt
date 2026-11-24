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
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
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
import com.baba.callvault.integrations.adb.AdbdState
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
import com.baba.callvault.server.ShizukuStatus
import com.baba.callvault.server.RecorderServerLauncher
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.utils.AppLogger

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
    private val voipDetector: VoipCallDetector? by lazy {
        val what = "App-call detection"
        val alwaysOn: (Throwable) -> Unit = { failure ->
            UnavailablePartLog.recordOnce(what, failure) { line -> CallEndLog.record(applicationContext, line) }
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
            reconcileAdbWatchers("tick")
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
                runCatching { TransportTimeline.recorderDied(applicationContext, "recorder down (first seen by the keep-alive tick)") }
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
            if (alive) {
                downStreak = 0
                // A live daemon ends any failure streak, however it came back. The streak used to clear only
                // when OUR relaunch succeeded, so a recorder brought back by something else — a re-pair from
                // the "Pairing expired" card, or a call's own launch — left Home on "Recording is down" while
                // it recorded fine (OP9, 2026-09-29).
                recoveryPolicy.onAttemptSucceeded()
                refusalLatch.clear() // a live recorder ends any remembered refusal (audit #14)
            } else {
                // Debounce: act only after DOWN_STREAK_THRESHOLD consecutive down reads, so a transient
                // binder blip doesn't trigger a relaunch (which would kill+respawn a daemon that was fine).
                // The first tick of a boot-started keep-alive is already debounced (review C48): nothing ran before it.
                val afterBoot = firstTickAfterBoot
                downStreak = RewarmDecisions.downStreakAfterTick(downStreak, alive = false, firstTickAfterBoot = afterBoot)
                if (afterBoot) AppLogger.i(TAG, "keep-alive: first tick after a boot start finds the recorder down — relaunching without waiting a second tick")
                if (downStreak >= DOWN_STREAK_THRESHOLD) maybeRewarm()
            }
            // A boot alert held back for Wi-Fi (audit #13): due once the grace is over and the recorder is still down.
            runCatching {
                if (com.baba.callvault.services.boot.DeferredBootAlert.shared.dueOnTick(alive, SystemClock.elapsedRealtime())) {
                    AppLogger.i(TAG, "keep-alive: the recorder is still down after the boot grace; posting the held-back alert")
                    SilentFailureNotifier.warnRecorderUnavailable(applicationContext)
                }
            }.onFailure { AppLogger.w(TAG, "Held-back boot alert check failed: ${it.message}") }
            runCatching { downAlert.onTick(alive) }
                .onFailure { AppLogger.w(TAG, "Recorder-down alert check failed: ${it.message}") }
            runCatching { autoBlockerTick(alive) }
                .onFailure { AppLogger.w(TAG, "Auto Blocker check failed: ${it.message}") }
            if (alive) requestMicPrivacyCheck()
            if (alive && usesAdb()) syncShellUsbRead()
            if (usesAdb()) timelineSnapshot(alive, "tick")
            // Another mode writes nothing: a pending marker only resolves (stale: ownership restored, switch left alone), on the timeline thread, never committing on main.
            else if (com.baba.callvault.integrations.adb.JoinToggleMarker(applicationContext).isPending()) timelineSnapshot(alive, "tick", writeSnapshot = false)
            healSharedNotice()
            // A disarm that waited for a call (audit #15); a cheap flag read when nothing is pending. Looks for no call itself.
            OfflineRecording.runPendingDisarmAsync(applicationContext, "keep-alive tick")
            // The recording folder, at most every few minutes and on its own thread (review C98): a folder deleted
            // between calls turns Home red and raises the alert before the next call, not after it.
            // Rides this existing tick (no timer of its own) and skips while a call is up (review 2026-11-20).
            com.baba.callvault.system.storage.RecordingFolderCheck.checkIfStale(
                this@DaemonKeepAliveService, "keep-alive tick", com.baba.callvault.system.storage.FolderWatchPlan.KEEP_ALIVE_GOOD_MAX_AGE_MS,
            )
            // R5: once a day, whether the phone's own settings can stop calls being recorded (one combined notice).
            // Rides this existing tick; cheap between checks, and logs its own failures without throwing.
            com.baba.callvault.system.health.RecordingRiskNotice.evaluate(
                this@DaemonKeepAliveService, com.baba.callvault.system.health.RecordingRiskNotice.Trigger.TICK,
            )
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
    private val micPrivacyRequested = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun requestMicPrivacyCheck() {
        if (!micPrivacyRequested.compareAndSet(false, true)) return
        if (!micPrivacyThread.post(micPrivacyWork)) micPrivacyRequested.set(false)
    }

    private val micPrivacyWork = Runnable {
        micPrivacyRequested.set(false)
        try {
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
        isSwitchedOff = { AppPreferences(applicationContext).getRecordingState() == RecordingState.STOPPED },
        nowMs = { SystemClock.elapsedRealtime() },
        describeCause = {
            val notice = ReadinessNoticeText.current(this, ready = false)
            val shizuku = runCatching { AppPreferences(applicationContext).getPrivilegedMode().needsShizuku }.getOrDefault(false)
            val reasonRes = when {
                notice == ReadinessNotice.STARTING || notice == ReadinessNotice.STUCK ->
                    if (shizuku) R.string.notif_health_recorder_text_shizuku else R.string.notif_health_down_generic_text
                else -> ReadinessNoticeText.textNow(this, notice)
            }
            RecorderDownAlertRunner.Cause(notice.name, LocalizedContext.of(this).getString(reasonRes), shizuku)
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
            // Tri-state on purpose: a build that redacts the setting reports every change as "off", and
            // treating that as the user's doing wipes the observation window and manufactures an
            // unrecordable window that never existed. Only a proven off counts as off.
            // The recorder's read describes the switch as it was; drop it and read again in the background.
            UsbDebuggingShellRead.forget()
            // Can change the answer (adbd restarts with the switch): a backed-off relaunch loop starts over (item 143).
            endBackoff("the USB debugging switch changed")
            refreshShellUsbRead()
            TransportTimeline.event(applicationContext, "USB debugging switch changed")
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
        Thread { readShellUsb() }.apply { isDaemon = true; name = "cv-usb-shell-read" }.start()
    }

    /**
     * The keep-alive tick's (and a Wireless debugging change's) version of [refreshShellUsbRead]: asks the recorder only
     * where nothing cheaper answers ([ShellReadNeed.READ]); where R1 answers it records that proof instead, with a shell
     * read's freshness. Each read is a fork+exec in the recorder, which used to run every awake minute.
     */
    private fun syncShellUsbRead() {
        Thread {
            val startedIn = UsbDebuggingShellRead.generation()
            val step = shellUsbReadGate.decide(AdbShell.usbDebuggingShellReadNeed(applicationContext))
            step.log?.let { AppLogger.i(TAG, it) }
            when (step.need) {
                ShellReadNeed.READ -> readShellUsb()
                ShellReadNeed.R1_DECIDES -> UsbDebuggingShellRead.noteProvenOnByR1(startedIn)
                ShellReadNeed.SETTING_DECIDES -> UsbDebuggingShellRead.markNotNeeded()
            }
        }.apply { isDaemon = true; name = "cv-usb-shell-read" }.start()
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

    /** One line of the always-on timeline, off the main thread (it reads several settings). */
    private fun timelineSnapshot(alive: Boolean, why: String, writeSnapshot: Boolean = true) {
        Thread {
            if (writeSnapshot) runCatching { TransportTimeline.snapshot(applicationContext, alive, why) }
            // Rides this existing off-main thread: a pending join-toggle marker is retried at every tick (item 143).
            if (why == "tick") runCatching { recoverInterruptedToggle("tick") }
        }.apply { isDaemon = true; name = "cv-timeline" }.start()
    }

    /** A relaunch not attempted, written once per reason in a row so a long outage is one line, not hundreds. */
    @Volatile private var lastSkip: String? = null
    private fun timelineSkip(reason: String) {
        if (reason == lastSkip) return
        lastSkip = reason
        TransportTimeline.event(applicationContext, "not relaunching: $reason")
    }

    /** Screen and lock changes go on the timeline: the screen-off adbd restart is the suspect on these phones. */
    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            if (!usesAdb()) return
            if (intent.action == ACTION_USB_STATE) {
                // Plugging or unplugging, or a USB mode change, is when adbd gets stopped (init.usb.configfs.rc); look at once (audit #4).
                requestEarlyAdbdCheck(AdbdEarlyCheckTrigger.USB_STATE_CHANGED)
                return
            }
            TransportTimeline.event(applicationContext, intent.action?.substringAfterLast('.') ?: "screen")
            timelineSnapshot(isDaemonAlive(), "screen")
            if (intent.action == android.content.Intent.ACTION_SCREEN_ON) {
                requestEarlyAdbdCheck(AdbdEarlyCheckTrigger.SCREEN_ON)
                MicOpAutoHeal.onWayBackMayHaveAppeared(applicationContext, MicOpHealPolicy.Trigger.SCREEN_ON)
                pairingProbe.nudge() // brings a lost-pairing probe forward (review C130); the next tick may run it
            }
        }
    }

    /** Screen off or device locked right now; an unreadable state counts as "someone may be there" (false). */
    private fun isScreenOffOrLocked(): Boolean {
        val interactive = runCatching { getSystemService(android.os.PowerManager::class.java)?.isInteractive }.getOrNull()
        val locked = runCatching { getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked }.getOrNull()
        return interactive == false || locked == true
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
            // The shell read and the commits below must not run on the main looper: handled on the watch thread (BabApps #407).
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

    /** Runs on the watch thread, never the main looper: it reads through the shell, commits and may wait. */
    private fun handleWirelessDebuggingChange() {
            if (!usesAdb() || wdWatch.stopped) return
            // While a recorder is alive, compare the two reads: a build that hides the switch is learnt as early as it can be.
            runCatching { WirelessDebuggingReading.learnRedaction(applicationContext) }
            // The shell's read where the app's own is redacted (QPR3): with only the hidden read, every off looked like an
            // off-while-already-off and the user's own off was never recorded (BabApps #407 review). No information (busy,
            // hung) is asked again, and changes nothing while it lasts.
            val wdState = WirelessDebuggingReading.stateWithRetry(applicationContext, attempts = 3, pauseMs = 700)
            if (wdWatch.stopped) return
            if (AutoBlocker.noteSwitchEvent(
                    isUsb = false, ownOnWriteRecent = AdbShell.didWeJustSetWirelessDebugging(enabled = true),
                    thisReadsOff = wdState == WdState.OFF, otherReadsOff = AdbShell.usbDebuggingState(applicationContext).isOff,
                )
            ) requestAutoBlockerCheck()
            if (wdState == WdState.UNKNOWN || wdState == WdState.NO_INFO) {
                // Nothing can say which way it went: no verdict, no flag changes. After every retry a "no answer" is the same as
                // a settled "unknown": the proof is dropped, unless the change is our own off.
                WirelessDebuggingReading.onChangeWithoutReading(applicationContext, wdState)
                // The change still moves everything that did not need the reading: a new port, the USB read, the recorder.
                com.baba.callvault.integrations.adb.ConnectPortFinder.onWirelessDebuggingChanged()
                // A real switch change can make a connect service appear, read or not: a backed-off relaunch must not ignore it (#143).
                // No releaseHold here: with no value there is nobody to ask whether the change was ours.
                endBackoff("the Wireless debugging switch changed")
                UsbDebuggingShellRead.forget()
                syncShellUsbRead()
                postToMain {
                    updateNotification(isDaemonAlive())
                    // A launch writes nothing here: the enable gate is unproven, so it only connects over what is already up.
                    if (!isDaemonAlive()) maybeRewarm(force = true)
                }
                return
            }
            val nowOn = wdState == WdState.ON
            val previouslySeenOn = lastSeenWirelessDebuggingOn
            val msSinceLastOn = lastWirelessDebuggingOnAtMs.takeIf { it != 0L }?.let { SystemClock.elapsedRealtime() - it }
            lastSeenWirelessDebuggingOn = nowOn
            if (nowOn) lastWirelessDebuggingOnAtMs = SystemClock.elapsedRealtime()
            // Any switch of Wireless debugging gives adbd a new port, so a port search that failed may run again (#65).
            com.baba.callvault.integrations.adb.ConnectPortFinder.onWirelessDebuggingChanged()
            endBackoff("the Wireless debugging switch changed")
            // A change that is not ours settles who owns the switch after a stale join-toggle marker (review N2).
            if (!AdbShell.didWeJustSetWirelessDebugging(nowOn) && !AdbShell.isOwnJoinToggleInFlight(applicationContext)) com.baba.callvault.integrations.adb.JoinToggleMarker(applicationContext).releaseHold()
            // The value the observer read (the app's own read is redacted on A17 QPR3, #407).
            val on = nowOn
            TransportTimeline.event(applicationContext, "Wireless debugging switch changed → ${if (on) "on" else "off"}")
            // A switch change: what was read or proven described the old switches. On, the app's own read can no longer
            // tell USB debugging, so the recorder's must be fresh now, not at the next tick.
            UsbDebuggingShellRead.forget()
            if (usesAdb()) syncShellUsbRead()
            val prefs = AppPreferences(applicationContext)
            if (on) {
                WirelessDebuggingReading.recordOff(applicationContext, nonUser = false) // on again: the next off starts unaccounted for
                wdWatch.removeCallbacks(settleWirelessDebuggingOffCause)
                AdbShell.userOffPending.clear()
                // On again, by anyone: nothing left to respect.
                // Remembered first: a quick revert of this on must put back what the user already had.
                wdUserFlagTracker.onSwitchedOn(prefs.wasWirelessDebuggingTurnedOffByUser(), SystemClock.elapsedRealtime())
                prefs.setWirelessDebuggingTurnedOffByUser(false)
                postToMain { MicOpAutoHeal.onWayBackMayHaveAppeared(applicationContext, MicOpHealPolicy.Trigger.WIRELESS_DEBUGGING_ON) }
                val alive = isDaemonAlive()
                postToMain { updateNotification(alive) }
                // CallVault writes the switch on only from inside a launch or a revival that goes on to launch, so
                // a forced relaunch here would start a second one alongside it — and a relaunch that overruns drops
                // the ADB connection the first is using.
                if (AdbShell.didWeJustSetWirelessDebugging(enabled = true)) return
                // The user's switch. If recording was paused waiting for it, resume now rather than at the next tick.
                if (!alive) postToMain { maybeRewarm(force = true) }
                prefs.setWirelessDebuggingEnabledByUs(false)
                runCatching { SilentFailureNotifier.clearWirelessDebuggingQuestion(applicationContext) }
                // The user acted: a refusal remembered for this network no longer stands (audit #14).
                if (refusalLatch.clear()) AppLogger.i(TAG, "Wireless debugging switched on by hand; the earlier refusal on this network no longer blocks retries")
                AppLogger.i(TAG, "Wireless debugging switched on by hand; it is the user\'s to manage")
                return
            }
            // Off. Only the user's own change may hold CallVault back — Android also writes it off, when it
            // refuses our write on an untrusted network and when Wi-Fi drops.
            val offCause = WirelessDebuggingOffCause.of(
                    // While our own join toggle is in flight an off is ours, however late the shell read delivered it.
                    weJustTurnedItOff = AdbShell.didWeJustSetWirelessDebugging(enabled = false) || AdbShell.isOwnJoinToggleInFlight(applicationContext),
                    weJustTurnedItOn = AdbShell.didWeJustSetWirelessDebugging(enabled = true),
                    wifi = WifiState.of(applicationContext),
                    wifiJustLost = wifiLostRecently(),
                    weJustRestartedAdbd = AdbShell.didWeJustRestartAdbd(),
                    msSinceLastOn = msSinceLastOn,
                    lastSeenOn = previouslySeenOn,
                    // Samsung forces it off together with USB debugging; the user's own tap is not that (BabApps #418). On this watch thread.
                    autoBlockerOff = AutoBlocker.explainsOff(applicationContext),
                    // Some phones write it off while shutting down (BabApps #408): Android's, not the user's.
                    duringShutdown = com.baba.callvault.integrations.adb.ShutdownWindow.isOpen(applicationContext),
                ).also {
                    // Always on (BabApps #419): this verdict is what later makes the enable gate respect the user or not.
                    WdOffVerdictLines.offVerdict(it, msSinceLastOn, previouslySeenOn, WifiState.of(applicationContext), wifiLostRecently())
                        .let { l -> AdbShell.decision(applicationContext, l.site, l.key, l.text) }
                }
            // Only an off that Android or CallVault explains may be switched on again by the restore rules and the shutdown hook.
            WirelessDebuggingReading.recordOff(applicationContext, nonUser = WirelessDebuggingReading.isProofOfNonUserOff(offCause))
            when (offCause) {
                WirelessDebuggingOffCause.OURS -> Unit
                WirelessDebuggingOffCause.ANDROID_REVERTED_AN_ON -> {
                    AppLogger.i(TAG, "Wireless debugging went off within ${WirelessDebuggingOffCause.ANDROID_REVERT_WINDOW_MS} ms of being switched on; Android reverting it, not the user's choice")
                    restoreUserFlagAfterRevert(prefs)
                }
                WirelessDebuggingOffCause.OFF_WHILE_ALREADY_OFF -> {
                    AppLogger.i(TAG, "Wireless debugging off event while the last value seen was already off; an on-off pair, not a user action")
                    restoreUserFlagAfterRevert(prefs)
                }
                WirelessDebuggingOffCause.AFTER_OUR_ADBD_RESTART ->
                    AppLogger.i(TAG, "Wireless debugging went off just after CallVault restarted adbd (another app, such as Shizuku, reacting); not the user's")
                WirelessDebuggingOffCause.ANDROID_NETWORK_CHANGED ->
                    AppLogger.i(TAG, "Wireless debugging went off as the phone left a Wi-Fi network; Android's doing, not the user's")
                WirelessDebuggingOffCause.ANDROID_REFUSED ->
                    AppLogger.i(TAG, "Android switched Wireless debugging off right after we turned it on (network not trusted)")
                WirelessDebuggingOffCause.ANDROID_NO_WIFI ->
                    AppLogger.i(TAG, "Wireless debugging went off with Wi-Fi; Android's doing, not the user's")
                WirelessDebuggingOffCause.ANDROID_SHUTDOWN ->
                    TransportTimeline.event(applicationContext, "Wireless debugging went off while the phone was shutting down; Android's doing, not the user's, so it is not held off after the reboot")
                WirelessDebuggingOffCause.ANDROID_AUTO_BLOCKER ->
                    TransportTimeline.event(applicationContext, "Wireless debugging went off and Samsung Auto Blocker explains it; not the user's, so it is not held off when Auto Blocker clears")
                WirelessDebuggingOffCause.USER -> {
                    // With no location permission BSSID reads as hidden, so identity is the network handle alone; a mesh
                    // roam keeps it. The settle step therefore also asks [linkChanges] for a link change near the off (audit #10).
                    // C99 (OP9): Android can write the switch off a few ms before Wi-Fi is reported gone, which reads
                    // exactly like a tap. So no verdict now: look again once the network has settled, and only then
                    // attribute it to the user (Wi-Fi never dropped, same network). One decision, so it cannot flip.
                    val offAtMs = SystemClock.elapsedRealtime()
                    // A fresh read, not a remembered one, which can be older than the flap that caused this off.
                    pendingOffWifiIdentity = WifiIdentity.of(applicationContext)
                    pendingOffMoment = OffMoment(
                        atMs = offAtMs,
                        screenOffOrLocked = isScreenOffOrLocked(),
                    )
                    AdbShell.userOffPending.start()
                    AppLogger.i(TAG, "Wireless debugging off with Wi-Fi up; waiting ${WirelessDebuggingSettledVerdict.SETTLE_WINDOW_MS} ms before calling it the user's")
                    wdWatch.removeCallbacks(settleWirelessDebuggingOffCause)
                    wdWatch.postDelayed(settleWirelessDebuggingOffCause, WirelessDebuggingSettledVerdict.SETTLE_WINDOW_MS)
                }
            }
            postToMain { updateNotification(isDaemonAlive()) }
    }

    /**
     * Takes back a "switched off by hand" that was really Wi-Fi going away.
     *
     * Left standing, it held recovery back for good: the keep-alive stands down while the user's switch is
     * respected, and nothing but the user switching it on again cleared it.
     */
    private val wdUserFlagTracker = com.baba.callvault.integrations.adb.WirelessDebuggingUserFlagTracker()

    /**
     * A revert verdict never removes a flag the user already had: the on that was reverted cleared it, so it is put back.
     * The relaunch paths read the flag again at the moment they decide to write the switch, so they see it restored.
     */
    private fun restoreUserFlagAfterRevert(prefs: AppPreferences) {
        val before = prefs.wasWirelessDebuggingTurnedOffByUser()
        val after = wdUserFlagTracker.flagAfterOff(
            WirelessDebuggingOffCause.ANDROID_REVERTED_AN_ON, before, SystemClock.elapsedRealtime(),
        )
        if (after == before) return
        prefs.setWirelessDebuggingTurnedOffByUser(after)
        AppLogger.i(TAG, "Restored 'Wireless debugging turned off by the user' = $after: the on just before was reverted")
    }

    @Volatile private var pendingOffWifiIdentity: String? = null

    /** The screen state read in the observer at the instant of the off (not later), as one immutable value (audit #10). */
    @Volatile private var pendingOffMoment: OffMoment? = null

    private val settleWirelessDebuggingOffCause = Runnable {
        // Cleared only in the finally, after the flag write: a recovery thread must see the marker or the flag, never neither.
        try {
            if (!usesAdb() || wdWatch.stopped) return@Runnable
            val prefs = AppPreferences(applicationContext)
            // Switched back on during the window: the on branch already handled it.
            when (WirelessDebuggingReading.stateWithRetry(applicationContext, attempts = 3, pauseMs = 700)) {
                WdState.ON -> return@Runnable
                WdState.UNKNOWN -> {
                    // Cannot tell: no user flag, and no proof that this off was not the user's (unless it is our own).
                    WirelessDebuggingReading.onChangeWithoutReading(applicationContext, WdState.UNKNOWN)
                    return@Runnable
                }
                // No answer after every retry: the same as unknown. Nothing is concluded; the proof survives only for our own off.
                WdState.NO_INFO -> {
                    WirelessDebuggingReading.onChangeWithoutReading(applicationContext, WdState.NO_INFO)
                    return@Runnable
                }
                WdState.OFF -> Unit
            }
            // One immutable value: when the off was seen and what the screen was then.
            val moment = pendingOffMoment ?: return@Runnable
            val offAtMs = moment.atMs
            val lostInWindow = lastWifiLostAtMs != 0L && lastWifiLostAtMs >= offAtMs
            // Who could have tapped? Only a real Wi-Fi network change a second before the off AND a screen that was off or a
            // device that was locked at that moment make it Android's. Screen on with a real change nearby is asked about.
            // Everything else is the user's. The foreground app proves nothing (a Quick Settings tile, adb or Tasker look the same).
            val realChange = linkChanges.evidenceFor(offAtMs)
            val attribution = LinkChangeAttribution.decide(
                screenOffOrLockedAtOff = moment.screenOffOrLocked,
                realNetworkChangeBeforeOff = realChange != null,
            )
            val linkChange = realChange.takeIf { attribution == OffAttribution.ANDROID }
            if (realChange != null) {
                val line = "Wireless debugging switch-off near a real Wi-Fi change ($realChange): screenOffOrLocked=${moment.screenOffOrLocked} → $attribution"
                AppLogger.i(TAG, line)
                runCatching { TransportTimeline.event(applicationContext, line) }
            }
            if (attribution == OffAttribution.ASK_USER) {
                // Stays the user's (the flag is set below); only their "No, turn it back on" lets CallVault switch it on.
                runCatching { SilentFailureNotifier.askWirelessDebuggingTurnedOff(applicationContext) }
                    .onFailure { AppLogger.w(TAG, "Could not post the Wireless debugging question: ${it.message}") }
            }
            val settled = WirelessDebuggingSettledVerdict.of(
                    identityAtOff = pendingOffWifiIdentity,
                    identityNow = WifiIdentity.of(applicationContext),
                    wifiNow = WifiState.of(applicationContext),
                    wifiLostInWindow = lostInWindow,
                    linkChange = linkChange,
                )
            // Proof for the restore rules and the shutdown hook: only an off that is not the user's.
            WirelessDebuggingReading.recordOff(applicationContext, nonUser = WirelessDebuggingReading.isProofOfNonUserOff(settled))
            when (settled) {
                WirelessDebuggingSettledVerdict.USER -> {
                    prefs.setWirelessDebuggingEnabledByUs(false)
                    prefs.setWirelessDebuggingTurnedOffByUser(true)
                    WdOffVerdictLines.settledUser(prefs.isWirelessDebuggingEnforced(), LinkChangeAttribution.REAL_CHANGE_WINDOW_MS)
                        .let { l -> AdbShell.decision(applicationContext, l.site, l.key, l.text) }
                }
                else -> {
                    WdOffVerdictLines.settledAndroid(settled, linkChange?.toString())
                        .let { l -> AdbShell.decision(applicationContext, l.site, l.key, l.text) }
                }
            }
            postToMain { updateNotification(isDaemonAlive()) }
    
        } finally {
            AdbShell.userOffPending.clear()
        }
    }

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
            endBackoff("Wi-Fi lost")
            wifiLostSinceRegistration = true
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
            endBackoff("Wi-Fi joined")
            // The callback also fires for a Wi-Fi that was already up when it was registered (every service start):
            // that is not a join, and it must not arm the toggle (review H1).
            if (isRealWifiJoin()) WifiJoinRecoveryPolicy.shared.onJoin()
        }
    }

    /** Ends the "no connect service" retry backoff because something that can change the answer happened. */
    private fun endBackoff(why: String) {
        if (ConnectServiceBackoff.shared.reset()) journal("retry backoff ended: $why")
    }

    /** An always-on line (the journal in every debug report) that also goes to the debug log. */
    private fun journal(text: String) {
        TransportTimeline.event(applicationContext, text)
        AppLogger.i(TAG, text)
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
            wirelessDebuggingReadable = runCatching { android.provider.Settings.Global.getInt(contentResolver, "adb_wifi_enabled") }.isSuccess,
            adbMode = usesAdb(),
            callInProgress = isCallInProgressNow(),
            refusalStands = refusalLatch.blocks(WifiIdentity.of(applicationContext), linkChanges.generation),
            relaunchEndedNoService = noService,
            neverTurnOff = prefs.isWirelessDebuggingNeverTurnOff(),
        )
        if (decision != WifiJoinRecoveryPolicy.Decision.TOGGLE) {
            // Quiet for the ordinary relaunch that has nothing to do with a join; a line only when a join is waiting.
            if (joinAtStart > 0L && decision != WifiJoinRecoveryPolicy.Decision.ALREADY_TRIED) {
                journal("Wi-Fi join #$joinAtStart: not toggling Wireless debugging: ${decision.reason}; connect port so far: ${ConnectPortFinder.lastOutcome}")
            }
            return
        }
        WifiJoinRecoveryPolicy.shared.markToggled(joinAtStart)
        journal("Wi-Fi join #$joinAtStart: the relaunch ended with no connect service; connect port so far: ${ConnectPortFinder.lastOutcome}; toggling adb_wifi_enabled 0 → 1 once")
        val result = AdbShell.toggleWirelessDebuggingForJoin(
            applicationContext,
            mayWriteNow = {
                // The last look before the first write.
                val reason = when {
                    !isRunning || !watchersForAdb -> "the service is stopping or the mode changed"
                    !usesAdb() -> "the mode changed"
                    isCallInProgressNow() -> "a call is in progress"
                    prefs.wasWirelessDebuggingTurnedOffByUser() || AdbShell.userOffPending.isPending() -> "the user switched Wireless debugging off"
                    else -> null
                }
                if (reason != null) journal("Wi-Fi join #$joinAtStart: not toggling Wireless debugging after all: $reason")
                reason == null
            },
            callUp = { isCallInProgressNow() },
        )
        when (result) {
            AdbShell.JoinToggle.ON_AFTER_TOGGLE -> {
                journal("Wi-Fi join #$joinAtStart: toggled adb_wifi_enabled, it reads on again; retrying the connection shortly")
                watchdogHandler.removeCallbacks(retryAfterJoinToggle)
                watchdogHandler.postDelayed(retryAfterJoinToggle, JOIN_RETRY_DELAY_MS)
            }
            AdbShell.JoinToggle.ANDROID_PUT_IT_BACK_OFF -> {
                // The same typed refusal the relaunch records: terminal until the network changes or the user switches it on.
                refusalLatch.onRefused(WifiIdentity.of(applicationContext), linkChanges.generation)
                journal("Wi-Fi join #$joinAtStart: toggled adb_wifi_enabled but Android put it back off: this network is not trusted for Wireless debugging, or its approval prompt is waiting for a tap; not retrying until the network changes or you switch it on")
                watchdogHandler.post { updateNotification(isDaemonAlive()) }
            }
            AdbShell.JoinToggle.WRITE_FAILED -> {
                journal("Wi-Fi join #$joinAtStart: toggling adb_wifi_enabled failed (a write was refused); the in-flight marker stays and the switch is put back on at the next keep-alive tick")
            }
            AdbShell.JoinToggle.BUSY ->
                journal("Wi-Fi join #$joinAtStart: another switch cycle is running; not toggling, the normal relaunch carries on")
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
    private fun recoverInterruptedToggle(why: String) {
        if (!isRunning) return
        AdbShell.recoverInterruptedJoinToggle(
            applicationContext, adbMode = usesAdb(),
            onAndroidRefused = { refusalLatch.onRefused(WifiIdentity.of(applicationContext), linkChanges.generation) },
        )?.let { journal("Wi-Fi join toggle ($why): $it") }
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
            journal("Wi-Fi join #$join: the recorder is up ${JOIN_CHECK_AFTER_MS / 1000} s after the toggle (connect: ${ConnectPortFinder.lastOutcome})")
        } else {
            journal(
                "Wi-Fi join #$join: Wi-Fi is up but there is still no connect service ${JOIN_CHECK_AFTER_MS / 1000} s after the toggle " +
                    "(wd=${AdbShell.isWirelessDebuggingEnabled(applicationContext)} wifi=${WifiState.of(applicationContext)} " +
                    "no-service streak=${ConnectServiceBackoff.shared.streak()}; connect: ${ConnectPortFinder.lastOutcome})",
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
        AppPauseWatch.start(applicationContext)
        ensureOwnChannel()

        // The debugging switches are our embedded ADB's business only. This service outlives a mode switch, so the
        // watchers are reconciled with the mode now and again at every start and tick (P1a review).
        reconcileAdbWatchers("create")
    }

    /** True while the debugging-switch observers, screen receiver and Wi-Fi callback are registered. */
    private var watchersForAdb = false

    /** Registers or drops the ADB watchers so they match the mode as it is NOW; one always-on line per change. */
    private fun reconcileAdbWatchers(why: String) {
        when (KeepAlivePolicy.reconcileWatchers(watchersForAdb, usesAdb())) {
            KeepAlivePolicy.WatcherAction.NONE -> return
            KeepAlivePolicy.WatcherAction.REGISTER -> registerAdbWatchers()
            KeepAlivePolicy.WatcherAction.UNREGISTER -> unregisterAdbWatchers()
        }
        val line = "keep-alive: ADB watchers ${if (watchersForAdb) "registered" else if (usesAdb()) "registration FAILED, retrying at the next tick" else "dropped"} ($why); mode=${AppPreferences(applicationContext).getPrivilegedMode()}"
        AppLogger.i(TAG, line)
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
        WirelessDebuggingReading.onWatchersRegistered(applicationContext)
        WirelessDebuggingReading.learnRedaction(applicationContext)
        val first = WirelessDebuggingReading.stateWithRetry(applicationContext, attempts = 3, pauseMs = 700)
        // The first look after a boot (BabApps #408): needs no recorder where the app's own read can be trusted.
        runCatching { ShutdownWdHook.firstLookAfterBoot(applicationContext, first) }
            .onFailure { AppLogger.w(TAG, "Could not take the first look after the boot: ${it.message}") }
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
        wdWatch.removeCallbacks(settleWirelessDebuggingOffCause)
        AdbShell.userOffPending.clear()
        // What was seen no longer describes what comes next: the proof goes with the watch.
        wdWatch.post(Runnable { WirelessDebuggingReading.onWatchersUnregistered(applicationContext) })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // It runs in every mode now (P1a), so there is nothing to stand down for. The ADB daemon guarantee is kept
        // elsewhere: every ADB path here is gated on usesAdb(), which reads the mode each time, so a keep-alive
        // left over from standalone cannot relaunch our daemon in Shizuku mode (the OP9 bug).
        logDecisionIfChanged(applicationContext)
        reconcileAdbWatchers("start command")
        if (intent?.getBooleanExtra(EXTRA_AFTER_BOOT, false) == true) bootStartTick.arm()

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
        if (!startedForeground) {
            // Nothing else would start it again (review R3): queue a bounded retry before giving up.
            KeepAliveRetry.schedule(
                applicationContext,
                (intent?.getIntExtra(EXTRA_RETRY_ATTEMPT, 0) ?: 0) + 1,
                "startForeground failed",
            )
            stopSelf()
            return START_NOT_STICKY
        }
        // Up in the foreground: a queued retry would only wake the app for nothing (BabApps #421).
        KeepAliveRetry.cancelIfPending(applicationContext)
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
            OfflineRecording.runPendingDisarmAsync(applicationContext, "call ended", callJustEnded = true)
        }
        // The Record button on the "Ask me" prompt. Handled after startForeground above, so the
        // service is always in a legal foreground state before any work begins.
        if (intent?.action == ACTION_VOIP_STOP) {
            AppLogger.i(TAG, "Stop pressed on the VoIP recording notification")
            VoipRecordingCoordinator.onCallEnded(applicationContext)
            return START_STICKY
        }
        if (intent?.action == ACTION_VOIP_FLAG_MOMENT) {
            VoipRecordingCoordinator.markMoment(applicationContext)
            return START_STICKY
        }
        if (intent?.action == ACTION_VOIP_PAUSE || intent?.action == ACTION_VOIP_RESUME) {
            VoipRecordingCoordinator.setPaused(applicationContext, intent.action == ACTION_VOIP_PAUSE)
            return START_STICKY
        }
        if (intent?.action == ACTION_VOIP_RECORD_NOW) {
            voipDetector?.startNow()
        }
        if (intent?.action == ACTION_CARRIER_CALL_STARTED) {
            voipDetector?.abortForCarrierCall()
        }

        // Recover the INSTANT the daemon dies (binder linkToDeath) — don't wait for the next poll.
        // On a real incoming call this is what races (and hopefully beats) the call after a long idle.
        RecorderConnection.onDeath = { onDaemonDiedImmediate() }
        // And say "ready" the moment any recorder connects, whoever started it.
        RecorderConnection.onConnected = {
            // Whoever brought it up, the "no connect service" run is over.
            if (ConnectServiceBackoff.shared.recordConnected()) journal("retry backoff ended: the recorder connected")
            // The phone's log around a USB-debugging-off event can only be read once the recorder is back.
            Thread {
                runCatching { UsbDebuggingRestorer.captureLogsIfPending(applicationContext) }
                    .onFailure { AppLogger.w(TAG, "Could not capture the USB-debugging log window: ${it.message}") }
                // The recorder is back: say what the phone made of Wireless debugging across the reboot (BabApps #407/#408),
                // and take down the request to switch it on by hand.
                runCatching { WirelessDebuggingReading.learnRedaction(applicationContext) }
                runCatching { ShutdownWdHook.reportAfterBoot(applicationContext) }
                    .onFailure { AppLogger.w(TAG, "Could not report the shutdown record: ${it.message}") }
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
     * Called from [RecorderConnection.onDeath] the moment the daemon binder dies — an authoritative
     * "process gone" signal (linkToDeath only fires on real death). Relaunch immediately, skipping the
     * poll interval AND the debounce. Posted to the handler so we're off the binder thread.
     */
    private val earlyAdbdGate = AdbdEarlyCheckPolicy.Gate()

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
        if (!usesAdb()) return
        // The confirming look is part of an admitted check; only a fresh event goes through the gate.
        if (!confirming && !earlyAdbdGate.admit(SystemClock.elapsedRealtime())) return
        // The early check exists to recover before a call (audit #4): a backed-off loop must not hold it up (item 143).
        endBackoff("early adbd check (${trigger.label})")
        Thread {
            runCatching {
                // Binder and preference reads happen here, not in the receiver on the main thread.
                if (!AdbdEarlyCheckPolicy.shouldRun(
                        usesAdb = usesAdb(),
                        recordingSwitchedOff = AppPreferences(applicationContext).getRecordingState() == RecordingState.STOPPED,
                        recorderAlive = isDaemonAlive(),
                    )
                ) return@runCatching
                val state = AdbShell.adbdState()
                val streak = AdbShell.observeAdbd()
                val look = "early adbd check (${trigger.label}${if (confirming) ", confirming look" else ""}): adbd=$state, " +
                    "stoppedChecks=${streak.checks}, stoppedFor=${streak.stoppedForMs}ms"
                AppLogger.i(TAG, "keep-alive: $look")
                if (state != AdbdState.STOPPED) return@runCatching
                TransportTimeline.event(applicationContext, look)
                // While Android's refusal of Wireless debugging stands on this network, an early check must not write it on either.
                if (!usesAdb()) return@runCatching
                val refusalStands = refusalLatch.blocks(WifiIdentity.of(applicationContext), linkChanges.generation)
                if (refusalStands) TransportTimeline.event(applicationContext, "early adbd check (${trigger.label}): a Wireless debugging refusal stands on this network; not switching it on")
                val revival = AdbShell.reviveAdbdIfStopped(
                    applicationContext, "early check (${trigger.label})",
                    mayEnable = AdbdEarlyCheckPolicy.mayEnableWirelessDebugging(usesAdb(), refusalStands),
                )
                TransportTimeline.event(applicationContext, "early adbd check (${trigger.label}) revival decision: $revival")
                if (!confirming && AdbdEarlyCheckPolicy.needsConfirmingLook(state, streak)) {
                    pendingConfirmTrigger = trigger
                    watchdogHandler.removeCallbacks(earlyConfirmRunnable)
                    watchdogHandler.postDelayed(earlyConfirmRunnable, AdbdEarlyCheckPolicy.CONFIRM_DELAY_MS)
                }
            }.onFailure { AppLogger.w(TAG, "keep-alive: early adbd check (${trigger.label}) failed: ${it.javaClass.simpleName}: ${it.message}") }
        }.apply { isDaemon = true; name = "cv-early-adbd-check" }.start()
    }

    private fun onDaemonDiedImmediate() {
        watchdogHandler.post {
            AppLogger.i(TAG, "keep-alive: binder-death signal — ${RecorderLogMarkers.RELAUNCH} immediately")
            // In every mode, and always on: what the phone says about adbd and the USB gadget right now (GH #89).
            runCatching { TransportTimeline.recorderDied(applicationContext) }
                .onFailure { AppLogger.w(TAG, "keep-alive: could not write the death line: ${it.message}") }
            downPeriodLogged.shouldWrite(down = true) // the tick must not repeat this period's line
            if (usesAdb()) {
                TransportTimeline.event(applicationContext, "recorder died")
                timelineSnapshot(false, "death")
            }
            lastReady = false
            updateNotification(false)
            // A death with adbd stopped behind it: look now and again shortly, so the revival does not wait for ticks (audit #4).
            requestEarlyAdbdCheck(AdbdEarlyCheckTrigger.RECORDER_DIED)
            downStreak = DOWN_STREAK_THRESHOLD // death confirmed — no debounce needed
            // Confirmed death (linkToDeath) is authoritative — relaunch NOW, bypassing the throttle.
            // The throttle exists to avoid HAMMERING a failed relaunch, NOT to delay a genuine recovery:
            // on OnePlus the daemon dies on every screen transition, so a death shortly after a prior
            // relaunch was being throttled — the cause of a long "starting up" window a call would race.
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
        // A recording on the local ADB fallback rides the very connection a relaunch drops or reconfigures (review C89).
        if (LocalFallbackLease.shared.expireIfStale()) {
            val line = "keep-alive: the local-fallback lease was held over ${LocalFallbackLease.MAX_HOLD_MS / 60_000} min; treating it as a missed release"
            AppLogger.w(TAG, line)
            runCatching { UsbDebuggingEvents.record(applicationContext, line) }
        }
        if (LocalFallbackLease.shared.active) {
            timelineSkip("a recording on the local fallback is using the ADB connection")
            return
        }
        // A switch change or confirmed death is new evidence: earn the open-port path a fresh set of tries.
        if (force) openPortFailures.reset()
        val offline = runCatching { AppPreferences(this).isOfflineRecordingEnabled() }.getOrDefault(false)
        // Every network, not the default one: a Wi-Fi without internet while mobile data is up is still Wi-Fi (review C34).
        if (!RewarmDecisions.wifiAllowsRelaunch(offline, WifiState.of(this))) {
            timelineSkip("no Wi-Fi and off-Wi-Fi recording is off")
            return // the WD relaunch path needs Wi-Fi; loopback doesn't
        }
        // Nothing to try while recovery is known to be impossible — the user turned the only way in off, or
        // USB debugging is off with no Wi-Fi. Seen on the emulator: the launcher retried every 12 s, logging a
        // refusal each time, for as long as the switch stayed off. The switch observer comes back here the
        // moment either switch changes, and the watchdog still ticks for Wi-Fi returning.
        val known = ReadinessNoticeText.current(this, ready = false)
        if (known == ReadinessNotice.NEEDS_WIFI || known == ReadinessNotice.AUTO_BLOCKER) {
            timelineSkip("recovery impossible: $known")
            updateNotification(false)
            return
        }
        // A run of "Wireless debugging publishes no connect service" slows the loop; a forced relaunch (a binder
        // death, the user's own switch) and anything that changes the answer (Wi-Fi, the switch) do not wait.
        if (!force) {
            val verdict = ConnectServiceBackoff.shared.check(SystemClock.elapsedRealtime())
            if (!verdict.allowed) {
                timelineSkip("backing off: Wireless debugging published no connect service ${verdict.streak} times in a row; trying again at the next slot, or at once when Wi-Fi or the Wireless debugging switch changes")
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
            recoverInterruptedToggle("relaunch")
            val noServiceStreak = ConnectServiceBackoff.shared.streak()
            if (noServiceStreak > ConnectServiceBackoff.DEFAULT_FREE_ATTEMPTS) {
                journal("retry backoff: trying again after $noServiceStreak no-connect-service failures in a row")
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
                timelineSkip("recovery impossible: $known (no open adb tcp port answers, or ${openPortFailures.count} launches through it failed)")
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
                    timelineSkip("Android refused Wireless debugging on this network: relaunching without writing the switch until the network changes or you switch it on")
                } else if (refusalLatch.clear()) {
                    val line = "keep-alive: the network changed since Android refused Wireless debugging; trying again"
                    AppLogger.i(TAG, line)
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
            if (!adbStillAllowed("revive adbd")) return@leavingAfter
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
                    if (!adbStillAllowed("re-enable Wireless debugging")) { rewarmGate.leave(); return@leavingAfter }
                    runCatching { AdbShell.enableWirelessDebugging(applicationContext) }
                        .onFailure { AppLogger.w(TAG, "keep-alive: could not re-enable Wireless debugging: ${it.message}") }
                }

                RecoveryStep.REBUILD_CONNECTION -> {
                    // The endpoint looks fine and attempts still time out, so stop trusting it: drop the
                    // connection outright, and make sure Wireless debugging is on so there is a second
                    // endpoint to reach even if the loopback one is the wedged half. Manually enabling
                    // Wireless debugging is exactly what un-wedged the 2026-08-18 device.
                    AppLogger.w(TAG, "keep-alive: relaunch keeps timing out — ${RecorderLogMarkers.ADB_REBUILD}")
                    if (!adbStillAllowed("rebuild the ADB connection")) { rewarmGate.leave(); return@leavingAfter }
                    runCatching { AdbShell.dropConnection(applicationContext) }
                        .onFailure { AppLogger.w(TAG, "keep-alive: could not drop the ADB connection: ${it.message}") }
                    if (!adbStillAllowed("re-enable Wireless debugging")) { rewarmGate.leave(); return@leavingAfter }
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
                            .onFailure { journal("Wi-Fi join #$joinAtStart: the toggle step failed unexpectedly: ${it.javaClass.simpleName}: ${it.message}") }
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
                val line = "keep-alive: Android refused Wireless debugging on this network; not retrying until the network changes or you switch it on"
                AppLogger.w(TAG, line)
                runCatching { TransportTimeline.event(applicationContext, line) }
            }
            TransportTimeline.event(
                applicationContext,
                "relaunch (force=$force offline=$offline) → $outcome in ${SystemClock.elapsedRealtime() - startedAt} ms",
            )
            timelineSnapshot(ok, "relaunch")
            // Feed the outcome back so a run of failures escalates instead of repeating unchanged. This comes
            // BEFORE the rescue below on purpose: on 2026-09-14 the rescue itself blocked, this line was never
            // reached, and six hours of relaunches never once escalated or told the user.
            if (ok) recoveryPolicy.onAttemptSucceeded() else recoveryPolicy.onAttemptFailed()
            if (ok) { openPortFailures.reset(); refusalLatch.clear() }
            else if (viaOpenPort) {
                val n = openPortFailures.recordFailure()
                AppLogger.w(TAG, "keep-alive: relaunch through the open tcp port failed ($outcome), $n in a row; stands down at ${RewarmDecisions.MAX_OPEN_PORT_FAILURES}")
            }
            if (outcome == LaunchOutcome.TIMED_OUT && adbStillAllowed("drop the timed-out ADB connection")) AdbShell.dropConnection(applicationContext)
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
        val line = "keep-alive: pairing probe → $result" + when (result) {
            PairingProbe.Result.CONNECTED -> "; the connect worked, so the pairing is clear again"
            PairingProbe.Result.REFUSED -> "; still refused, standing down until the next probe"
            PairingProbe.Result.BUSY -> "; the ADB connect lock was busy, not waited for"
            PairingProbe.Result.CANCELLED_BEFORE_CONNECT, PairingProbe.Result.CANCELLED_AFTER_CONNECT -> "; a recorder bring-up started and cancelled it"
        }
        AppLogger.i(TAG, line)
        TransportTimeline.event(applicationContext, line)
        return result
    }

    /**
     * Runs [RecorderServerLauncher.ensureServerRunning] under a hard time bound, so this service can
     * never be left waiting on it forever.
     *
     * `ensureServerRunning` takes `AdbShell.heavyOperationLock` and then `AdbShell.ensureConnected`,
     * which is unbounded: on a `CLOSE_WAIT` socket it blocks with no timeout. On 2026-07-30 that cost a
     * device ~21 hours of silently missed recordings — one hung call latched the old `rewarming` flag
     * and the watchdog never relaunched again.
     *
     * On timeout the worker is abandoned (it is a daemon thread), its stack goes to the log, and the caller
     * — after recording the failure — drops the ADB connection, which unblocks its read so it can die and
     * release the lock. Without that drop the abandoned thread keeps
     * `heavyOperationLock` and every later attempt piles up behind it — bounded, but never succeeding.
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
        runCatching { worker.join(LAUNCH_BUDGET_MS) }
        if (worker.isAlive) {
            AppLogger.w(
                TAG,
                "keep-alive: relaunch still blocked after ${LAUNCH_BUDGET_MS}ms — abandoning it and " +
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
    private fun rebindShizuku(force: Boolean) {
        // Shizuku not running (after a reboot, before the user starts it): asking again every 20 s only fills the log
        // and spends battery. The status notice and R1 alert already say so; resume the moment it is READY.
        val status = runCatching { RecorderBackend.shizukuStatus(applicationContext) }.getOrNull()
        if (status != null && status != ShizukuStatus.READY) {
            if (status != lastShizukuSkipStatus) {
                lastShizukuSkipStatus = status
                AppLogger.i(TAG, "keep-alive (Shizuku): not asking for the recorder while Shizuku is $status")
            }
            return
        }
        lastShizukuSkipStatus = null
        if (!rewarmGate.tryEnter(SystemClock.elapsedRealtime(), force)) return
        Thread {
            AppLogger.i(TAG, "keep-alive (Shizuku): recorder down — asking Shizuku for it again (force=$force)")
            val outcome = try { launchDaemonBounded() } finally { rewarmGate.leave() }
            if (outcome == LaunchOutcome.CONNECTED) watchdogHandler.post { lastReady = true; updateNotification(true) }
        }.apply { isDaemon = true; name = "cv-keepalive-rebind" }.start()
    }

    /** Re-checks the mode right before an ADB action of a relaunch that began in standalone; logs an abort once, always-on. */
    private fun adbStillAllowed(step: String): Boolean {
        if (usesAdb()) return true
        val line = "keep-alive: relaunch aborted before '$step': the mode changed to ${AppPreferences(applicationContext).getPrivilegedMode()}"
        AppLogger.i(TAG, line)
        runCatching { UsbDebuggingEvents.record(applicationContext, line) }
        return false
    }

    private var lastShizukuSkipStatus: ShizukuStatus? = null

    private fun usesAdb(): Boolean =
        KeepAlivePolicy.mayUseAdb(AppPreferences(applicationContext).getPrivilegedMode())

    /** How a bounded relaunch ended. A timeout also needs its ADB connection dropped. */
    private enum class LaunchOutcome { CONNECTED, FAILED, TIMED_OUT }

    /** Tells the user CallVault undid their Wireless-debugging change, and why. Dismissible, silent. */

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
                if (lastNoticeWasAllowPrompt) "notice shown: tap Allow if Android asks about wireless debugging on this network (Wi-Fi is up, the recorder is down, no connect service found)"
                else "notice cleared: the \"tap Allow\" notice is gone (now $notice)",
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
        // Nobody else clears the alert once this service is gone (review R1 follow-up).
        runCatching { downAlert.onServiceStopping("service destroyed") }
        AppPauseWatch.stop()
        unregisterAdbWatchers()
        serviceDestroyed = true
        autoBlockerThread.stop()
        micPrivacyThread.stop()
        wdWatch.stop() // quits after the stop record above has been written; nothing restarts it
        runCatching { voipDetector?.stop() }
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
        val isRecoveryStuck: Boolean get() = stuckRecovery.isStuck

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
                val line = decisionLog.lineIfChanged(
                    KeepAlivePolicy.decision(prefs.getPrivilegedMode(), prefs.isVoipRecordingEnabled()),
                ) ?: return
                AppLogger.i(TAG, line)
                UsbDebuggingEvents.record(context, line)
            }.onFailure { AppLogger.w(TAG, "Could not log the keep-alive decision: ${it.message}") }
        }

        /** Which retry started this run (review R3); absent on a normal start. */
        internal const val EXTRA_RETRY_ATTEMPT = "keep_alive_retry_attempt"

        /** Set by the boot receiver: the first watchdog tick need not wait for a second down reading (review C48). */
        internal const val EXTRA_AFTER_BOOT = "keep_alive_after_boot"

        /** Start (or no-op if already running) the persistent keep-alive anchor. Safe to call repeatedly. */
        fun start(context: Context) {
            // A refused start used to leave the keep-alive down with nothing to try again (review R3).
            if (!startOnce(context, retryAttempt = 0)) KeepAliveRetry.schedule(context, 1, "start refused")
        }

        /** [start] for the boot receiver: the first tick relaunches a down recorder at once (review C48). */
        fun startAfterBoot(context: Context) {
            if (!startOnce(context, retryAttempt = 0, afterBoot = true)) {
                AppLogger.w(TAG, "boot start of the keep-alive refused; the retry does not carry the after-boot flag, so its first tick is debounced as usual")
                KeepAliveRetry.schedule(context, 1, "start refused")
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
            if (!startOnce(context, retryAttempt = 0)) KeepAliveRetry.schedule(context, 1, "start refused at app start", fromAppStart = true)
        }

        /** One start attempt. False only when Android refused the foreground start; a switched-off recorder counts as done. */
        internal fun startOnce(context: Context, retryAttempt: Int, afterBoot: Boolean = false): Boolean {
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
            runCatching { context.stopService(Intent(context, DaemonKeepAliveService::class.java)) }
        }
    }
}
