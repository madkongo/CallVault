/*
 * AdbPairingService — foreground service that drives ADB wireless pairing with an
 * inline-reply notification, so the user only types the 6-digit code.
 *
 * Ported/adapted from RikkaApps/Shizuku (Apache-2.0):
 *   manager/src/main/java/moe/shizuku/manager/adb/AdbPairingService.kt
 * Differences: the actual pairing call uses libadb-android via [AdbConnectionManager]
 * (reusing our persisted key identity) instead of Shizuku's AdbPairingClient.
 *
 * Flow:
 *   start  → run mDNS discovery for _adb-tls-pairing._tcp, post "searching" notification
 *   found  → post "service found" notification with a RemoteInput reply action
 *   reply  → user types code in the notification → pair("127.0.0.1", port, code)
 *   result → post success / failure notification
 */

package com.baba.callvault.integrations.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.baba.callvault.MainActivity
import com.baba.callvault.ui.navigation.NotificationDestination
import com.baba.callvault.R
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import com.baba.callvault.utils.safelog.templates.SetupLines

class AdbPairingService : Service() {

    private var adbMdns: AdbMdns? = null
    private var started = false

    // Guards against running the pairing handshake more than once (e.g. a re-delivered ACTION_REPLY
    // or a double notification reply) — which would post a second, confusing "Paired ✓" notification.
    @Volatile
    private var pairingHandled = false

    // ---- "Wait for Wireless debugging" pre-state ----
    // When ACTION_START arrives while Wireless debugging (WD) is OFF, we don't start mDNS discovery
    // yet. Instead we post a "waiting" foreground notification and watch the adb_wifi_enabled global
    // setting; the moment the user toggles WD on we transition into the normal discovery flow. This
    // lets the user tap "Open Wireless debugging" once and never return to CallVault to authorize.
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wdObserver: ContentObserver? = null
    private val wdTimeoutRunnable = Runnable { onWaitTimedOut() }

    override fun onCreate() {
        super.onCreate()
        active = true
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_pairing_channel),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                setSound(null, null)
                setShowBadge(false)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification: Notification? = when (intent?.action) {
            ACTION_START -> onStart()
            ACTION_REPLY -> {
                val code = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(REMOTE_INPUT_KEY)?.toString().orEmpty()
                val port = intent.getIntExtra(EXTRA_PORT, -1)
                val host = intent.getStringExtra(EXTRA_HOST)?.takeIf { it.isNotBlank() } ?: LOOPBACK_HOST
                if (port != -1) onInput(code, port, host) else onStart()
            }
            ACTION_STOP -> {
                stopWaitingForWd(); stopSearch()
                stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); null
            }
            else -> return START_NOT_STICKY
        }
        if (notification != null) {
            runCatching {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }.onFailure {
                SetupLog.e(LOG, SafeLine.of(SetupLines.PAIR_FOREGROUND_FAILED), it)
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
            }
        }
        // NOT_STICKY: pairing is a one-shot, user-driven flow. We must never let the system
        // re-deliver ACTION_REPLY (which would re-run the handshake and post a duplicate "Paired ✓").
        return START_NOT_STICKY
    }

    /**
     * ACTION_START entry. If Wireless debugging is already ON we start mDNS discovery immediately
     * (the original behaviour). If it is OFF we enter the WAITING pre-state instead — see
     * [beginWaitingForWd] — and only start discovery once the user toggles WD on.
     */
    private fun onStart(): Notification {
        SetupLog.i(LOG, SafeLine.of(SetupLines.PAIR_ACTION_START, Arg.flag(started), Arg.ms(sinceCreateMs()), wdReadForLog()))
        if (started) return searchingNotification()
        // Pairing is over Wi-Fi: with none, say so now and offer a retry, instead of waiting for a dialog that cannot come (N2-070).
        if (WifiState.of(applicationContext) == WifiState.NOT_CONNECTED) return endedWith(PairingOutcome.NO_WIFI)
        return if (AdbShell.isWirelessDebuggingEnabled(applicationContext)) {
            SetupLog.i(LOG, SafeLine.of(SetupLines.PAIR_WD_READS_ON))
            beginDiscovery()
            searchingNotification()
        } else {
            beginWaitingForWd()
            waitingForWdNotification()
        }
    }

    /** When this service instance was created, so every pairing line can say how long into the attempt it is. */
    private val createdAtMs = SystemClock.elapsedRealtime()
    private fun sinceCreateMs(): Long = SystemClock.elapsedRealtime() - createdAtMs

    /**
     * What this phone says about Wireless debugging, raw, for the log.
     *
     * Android 17 QPR3 betas hide `adb_wifi_enabled` from apps (it reads as missing or 0 whatever the truth), and
     * the bare boolean [AdbShell.isWirelessDebuggingEnabled] cannot tell "off" from "hidden". So the raw read
     * (-1 = the key is absent), the two corroborating facts and the platform are all printed. Never throws.
     */
    private fun wdReadForLog(): Arg {
        val raw = runCatching { Arg.status(WirelessDebuggingReading.rawAppOr(applicationContext, -1)) }
            .getOrElse { Arg.line(SafeLine.of(SetupLines.PAIR_READ_THREW, Arg.cls(it))) }
        val adbd = runCatching { Arg.code(AdbShell.adbdState()) }.getOrDefault(AdbWords.word(AdbLines.WORD_QUESTION))
        val grant = runCatching { Arg.flag(AdbShell.hasWriteSecureSettings(applicationContext)) }.getOrDefault(AdbWords.word(AdbLines.WORD_QUESTION))
        return Arg.line(SafeLine.of(SetupLines.PAIR_WD_READ, raw, adbd, grant, Arg.count(Build.VERSION.SDK_INT), Arg.deviceModel()))
    }

    /** Whether this phone's Wireless debugging read is untrustworthy, so every mDNS callback goes to the journal. */
    private fun reportsNsd(): Boolean {
        val raw = runCatching { WirelessDebuggingReading.rawAppOr(applicationContext, -1) }.getOrDefault(-1)
        return PairingWaitPolicy.settingMayBeHidden(Build.VERSION.SDK_INT, raw)
    }

    /** Begins mDNS discovery for the pairing service. Idempotent via [started]. */
    private fun beginDiscovery() {
        if (started) return
        started = true
        val begun = SystemClock.elapsedRealtime()
        SetupLog.i(LOG, SafeLine.of(SetupLines.PAIR_DISCOVERY_STARTED, Arg.ms(sinceCreateMs())))
        // The discovery has a cap of its own, with Wireless debugging on too: a dialog that never opens ends in a notice (N2-070).
        mainHandler.postDelayed(discoveryCapRunnable, DISCOVERY_CAP_MS)
        // A pairing service on this phone's own address with nothing on loopback (Q10): the notice carries the address to dial.
        val mdns = AdbMdns(this, MdnsService.PAIRING, label = if (reportsNsd()) MdnsLabel.DISCOVERY else null, acceptAddressOnly = true) { port ->
            SetupLog.i(LOG, SafeLine.of(SetupLines.PAIR_SERVICE_PORT, Arg.status(port), Arg.ms(SystemClock.elapsedRealtime() - begun)))
            if (port > 0) {
                portFound = true
                val host = adbMdns?.let { if (it.loopbackListening) null else it.resolvedHost }
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, foundNotification(port, host))
            }
        }
        adbMdns = mdns
        mdns.start()
    }

    @Volatile private var portFound = false
    private val discoveryCapRunnable = Runnable {
        val outcome = PairingNotices.discoveryCapOutcome(pairingHandled, portFound) ?: return@Runnable
        SetupLog.w(LOG, SafeLine.of(SetupLines.PAIR_ENDED, Arg.line(outcome.line()), Arg.ms(sinceCreateMs())))
        finishWith(outcome)
    }

    /**
     * Registers a [ContentObserver] on the adb_wifi_enabled global setting and a safety timeout.
     * When WD flips on we cancel the timeout, unregister the observer, start discovery, and swap the
     * foreground notification to the "searching" one — all without the user returning to CallVault.
     * Idempotent: a second ACTION_START while already waiting is a no-op.
     */
    private fun beginWaitingForWd() {
        if (wdObserver != null) return
        SetupLog.i(LOG, SafeLine.of(SetupLines.PAIR_WAITING_FOR_WD, Arg.flag(reportsNsd()), Arg.flag(PairingWaitPolicy.usesPathWording(Build.VERSION.SDK_INT))))
        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                SetupLog.i(LOG, SafeLine.of(SetupLines.PAIR_WD_CHANGED, Arg.ms(sinceCreateMs()), wdReadForLog()))
                // A read that Android hides from apps (A17 QPR3, #92) says "off" whatever the truth, and the wait would run out with the
                // dialog open: a change seen while the read cannot be trusted starts the discovery instead of trusting the 0. If the
                // switch is really off, discovery finds nothing and the discovery cap ends it with a notice.
                val hidden = reportsNsd()
                if (AdbShell.isWirelessDebuggingEnabled(applicationContext) || hidden) {
                    SetupLog.i(LOG, SafeLine.of(if (hidden) SetupLines.PAIR_WD_CHANGE_HIDDEN else SetupLines.PAIR_WD_TURNED_ON))
                    stopWaitingForWd()
                    beginDiscovery()
                    runCatching {
                        getSystemService(NotificationManager::class.java)
                            .notify(NOTIFICATION_ID, searchingNotification())
                    }.onFailure { SetupLog.e(LOG, SafeLine.of(SetupLines.PAIR_NOTIFY_FAILED), it) }
                }
            }
        }
        wdObserver = observer
        runCatching {
            val uri = Settings.Global.getUriFor("adb_wifi_enabled")
            contentResolver.registerContentObserver(uri, false, observer)
        }.onFailure {
            SetupLog.e(LOG, SafeLine.of(SetupLines.PAIR_OBSERVER_FAILED), it)
            wdObserver = null
        }
        mainHandler.postDelayed(wdTimeoutRunnable, WD_WAIT_TIMEOUT_MS)
        // Probe: on a phone that hides adb_wifi_enabled (Android 17 QPR3 betas) the read above stays "off" while
        // Wireless debugging is really on, and the wait would run out with nothing found. A pairing service
        // that is actually advertised proves it is on, so listen for one while waiting; if one shows up, carry
        // on into normal discovery. The probe changes no setting and posts nothing by itself.
        val probeStart = SystemClock.elapsedRealtime()
        probe = AdbMdns(this, MdnsService.PAIRING, label = if (reportsNsd()) MdnsLabel.PROBE else null) { port ->
            if (port > 0) mainHandler.post {
                if (wdObserver == null || started) return@post
                SetupLog.w(LOG, SafeLine.of(SetupLines.PAIR_ADVERTISED_WHILE_OFF, Arg.status(port), Arg.ms(SystemClock.elapsedRealtime() - probeStart), wdReadForLog()))
                stopWaitingForWd()
                beginDiscovery()
                runCatching {
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, searchingNotification())
                }
            }
        }.also { it.start() }
        // Heartbeats: what the setting reads while the user is in the system pairing dialog, with timings.
        for (delayMs in WAIT_HEARTBEATS_MS) mainHandler.postDelayed({
            if (wdObserver != null) SetupLog.i(LOG, SafeLine.of(SetupLines.PAIR_STILL_WAITING, Arg.ms(sinceCreateMs()), wdReadForLog()))
        }, delayMs)
    }

    /** The log-only-until-proven mDNS listener used while waiting. See [beginWaitingForWd]. */
    private var probe: AdbMdns? = null

    /** Tears down the WD-waiting observer + timeout. Safe to call when not waiting. */
    private fun stopWaitingForWd() {
        // Everything posted to this service's own handler is waiting-state work (timeout, heartbeats, probe hand-off).
        mainHandler.removeCallbacksAndMessages(null)
        probe?.stop()
        probe = null
        wdObserver?.let { obs ->
            runCatching { contentResolver.unregisterContentObserver(obs) }
                .onFailure { SetupLog.d(LOG, SafeLine.of(SetupLines.PAIR_UNREGISTER_IGNORED, Arg.failure(it))) }
        }
        wdObserver = null
    }

    /** Safety net: WD never turned on within the timeout — tear down and stop the service. */
    private fun onWaitTimedOut() {
        SetupLog.w(LOG, SafeLine.of(SetupLines.PAIR_WD_TIMEOUT, Arg.ms(sinceCreateMs()), wdReadForLog()))
        stopWaitingForWd()
        finishWith(PairingOutcome.WD_NEVER_ON)
    }

    /** Posts the notice for an ending that did not pair, with [Try again], and lets the service go (it keeps the notice). */
    private fun finishWith(outcome: PairingOutcome) {
        stopWaitingForWd()
        stopSearch()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, outcomeNotification(outcome))
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    /** An ending at the very start (no Wi-Fi): the notice goes out as the foreground notification and the service goes at once. */
    private fun endedWith(outcome: PairingOutcome): Notification {
        SetupLog.w(LOG, SafeLine.of(SetupLines.PAIR_ENDED, Arg.line(outcome.line()), Arg.ms(sinceCreateMs())))
        mainHandler.post { stopForeground(STOP_FOREGROUND_DETACH); stopSelf() }
        return outcomeNotification(outcome)
    }

    private fun onInput(code: String, port: Int, host: String): Notification {
        // Ignore a second/redelivered reply so we never pair twice or post a duplicate result.
        if (pairingHandled) return workingNotification()
        pairingHandled = true
        mainHandler.removeCallbacks(discoveryCapRunnable)
        CoroutineScope(Dispatchers.IO).launch {
            // The code itself is never logged, only its length.
            SetupLog.i(LOG, SafeLine.of(SetupLines.PAIR_CODE_SUBMITTED, Arg.count(code.length), Arg.port(port), Arg.ms(sinceCreateMs())))
            val pairStart = SystemClock.elapsedRealtime()
            // A manager of its own and a deadline (N2-035): a handshake that never answers must not hold the lock every connect needs.
            val result = PairingRun.run(PairingRun.PAIR_BUDGET_MS, log = { SetupLog.w(LOG, it) }) {
                AdbConnectionManager.forPairing(applicationContext).pair(host, port, code)
            }
            val pairedFor = SystemClock.elapsedRealtime() - pairStart
            SetupLog.i(
                LOG,
                when (result) {
                    PairingRun.Result.Paired -> SafeLine.of(SetupLines.PAIR_RETURNED, Arg.flag(true), Arg.ms(pairedFor))
                    PairingRun.Result.Rejected -> SafeLine.of(SetupLines.PAIR_RETURNED, Arg.flag(false), Arg.ms(pairedFor))
                    is PairingRun.Result.Threw -> SafeLine.of(SetupLines.PAIR_RETURNED_EXCEPTION, Arg.cls(result.error), Arg.ms(pairedFor))
                    PairingRun.Result.TimedOut -> SafeLine.of(SetupLines.PAIR_TIMED_OUT, Arg.ms(pairedFor))
                    PairingRun.Result.Busy -> SafeLine.of(SetupLines.PAIR_BUSY)
                },
            )
            stopWaitingForWd()
            stopSearch()
            val nm = getSystemService(NotificationManager::class.java)
            val outcome = PairingOutcome.of(result)
            if (outcome == null) {
                SetupLog.i(LOG, SafeLine.of(SetupLines.PAIR_SUCCEEDED, Arg.port(port)))
                // pair() returning true is a claim, not proof (G04-C, #405): the paired flag waits for a connect that works. One bounded
                // look, never writing the switch; a connect from any path settles it later.
                PairingProof.noteClaimed(applicationContext)
                // A new pairing is a new entry in Android's keystore: the pairing clock starts over (BabApps #496, round 2 H1).
                try {
                    PairingClockReset.onPaired(
                        PairingClockStore(applicationContext),
                        System.currentTimeMillis(),
                        limitMs = KeepPaired.systemLimit(applicationContext).read()?.takeIf { it > 0L } ?: PairingRefreshPolicy.ANDROID_DEFAULT_LIMIT_MS,
                    ) {
                        com.baba.callvault.system.health.SilentFailureNotifier.clearCannotRefreshPairing(applicationContext)
                    }
                    PairingRefreshRunner.replan(applicationContext)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    SetupLog.w(LOG, SafeLine.of(SetupLines.PAIR_CLOCK_RESET_FAILED, Arg.cls(e)))
                }
                val proven = runCatching { AdbShell.probePairing(applicationContext, PROOF_CONNECT_BUDGET_MS) }.getOrNull() == true
                if (PairingNotices.pairedNotice(proven) == PairingNotices.PairedNotice.SUCCESS) {
                    // Pairing itself is the slow-but-bounded part the user is waiting on. The privileged daemon is NOT needed until the
                    // first recording and launching it is the slow ~10s dance, so the tappable success notice goes out NOW and the daemon
                    // is pre-warmed in the background while this (still-foreground) service stays alive.
                    nm.notify(NOTIFICATION_ID, resultNotification(
                        getString(R.string.notif_pairing_success_title),
                        getString(R.string.notif_pairing_success_text),
                        tapToOpen = true,
                    ))
                } else {
                    val cause = unprovenCause()
                    SetupLog.w(LOG, SafeLine.of(SetupLines.PAIR_UNPROVEN, Arg.line(cause.line())))
                    nm.notify(NOTIFICATION_ID, resultNotification(
                        getString(R.string.notif_pairing_unproven_title),
                        getString(R.string.notif_pairing_unproven_text, getString(cause.textRes)),
                        tapToOpen = true,
                    ))
                }
                runCatching { RecorderBackend.ensureRunning(applicationContext) }
                    .onFailure { SetupLog.e(LOG, SafeLine.of(SetupLines.PAIR_ENSURE_FAILED), it) }
            } else {
                val failure = (result as? PairingRun.Result.Threw)?.error
                SetupLog.e(
                    LOG,
                    failure?.let { SafeLine.of(SetupLines.PAIR_FAILED, Arg.port(port), Arg.failure(it)) }
                        ?: if (outcome == PairingOutcome.WRONG_CODE) SafeLine.of(SetupLines.PAIR_FAILED_WRONG_CODE, Arg.port(port))
                        else SafeLine.of(SetupLines.PAIR_ENDED, Arg.line(outcome.line()), Arg.ms(sinceCreateMs())),
                    failure,
                )
                nm.notify(NOTIFICATION_ID, outcomeNotification(outcome))
            }
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf()
        }
        return workingNotification()
    }

    /** Why the connect after a successful pairing did not come up, as the text that finishes "can't reach Wireless debugging yet: ..." (N2-070). */
    private fun unprovenCause(): UnprovenCause =
        UnprovenCause.of(WifiState.of(applicationContext)) { AdbShell.isWirelessDebuggingEnabled(applicationContext) }

    /** A tap on the (success) notification opens CallVault so onboarding can continue. */
    private fun openAppIntent(): PendingIntent {
        val i = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(NotificationDestination.EXTRA, NotificationDestination.Pairing.key)
        // REQ_OPEN is retired in favour of the destination's own request code: every Intent into
        // MainActivity looks the same to PendingIntent, so the codes have to be allocated in one
        // place or two notifications silently share one. See NotificationDestination.requestCode.
        return PendingIntent.getActivity(
            this, NotificationDestination.Pairing.requestCode, i,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun stopSearch() {
        if (!started) return
        started = false
        adbMdns?.stop()
        adbMdns = null
    }

    override fun onDestroy() {
        super.onDestroy()
        active = false
        stopWaitingForWd()
        stopSearch()
    }

    /** Its notification text follows the app's language, not only the phone's (BabApps item 123). */
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(LocalizedContext.of(newBase))

    override fun onBind(intent: Intent?): IBinder? = null

    // ---- Notifications ----

    private fun builder() = Notification.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_mic) // the app's own icon: the system download arrow read as a download in progress (N2-130)

    private fun searchingNotification(): Notification =
        builder()
            .setContentTitle(getString(R.string.notif_pairing_searching_title))
            .setContentText(getString(R.string.notif_pairing_searching_text))
            .addAction(stopAction())
            .build()

    private fun waitingForWdNotification(): Notification =
        builder()
            .setContentTitle(getString(R.string.notif_pairing_waiting_wd_title))
            .setContentText(
                getString(
                    if (PairingWaitPolicy.usesPathWording(Build.VERSION.SDK_INT)) R.string.notif_pairing_waiting_wd_text_path
                    else R.string.notif_pairing_waiting_wd_text
                )
            )
            .setOngoing(true)
            .addAction(stopAction())
            .build()

    private fun foundNotification(port: Int, host: String?): Notification =
        builder()
            .setContentTitle(getString(R.string.notif_pairing_found_title))
            .setContentText(getString(R.string.notif_pairing_found_text))
            .addAction(replyAction(port, host))
            .build()

    /** The notice for a pairing that ended without a pairing, naming what to do, with [Try again] (N2-070). */
    private fun outcomeNotification(outcome: PairingOutcome): Notification {
        val text = getString(PairingNotices.failTextRes(outcome))
        val tryAgain = PendingIntent.getForegroundService(
            this, REQ_TRY_AGAIN, Intent(this, AdbPairingService::class.java).setAction(ACTION_START),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return builder()
            .setContentTitle(getString(R.string.notif_pairing_failed_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .addAction(Notification.Action.Builder(null, getString(R.string.notif_pairing_action_try_again), tryAgain).build())
            .build()
    }

    private fun workingNotification(): Notification =
        builder()
            .setContentTitle(getString(R.string.notif_pairing_working_title))
            .setContentText(getString(R.string.notif_pairing_working_text))
            .setOngoing(true)
            .setProgress(0, 0, true) // indeterminate — reassures the user something is happening
            .build()

    private fun resultNotification(title: String, text: String, tapToOpen: Boolean = false): Notification =
        builder()
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .apply {
                if (tapToOpen) {
                    setContentIntent(openAppIntent())
                    setAutoCancel(true)
                }
            }
            .build()

    private fun stopAction(): Notification.Action {
        val pi = PendingIntent.getService(
            this, REQ_STOP, Intent(this, AdbPairingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Action.Builder(null, getString(R.string.notif_pairing_action_stop), pi).build()
    }

    private fun replyAction(port: Int, host: String?): Notification.Action {
        val remoteInput = RemoteInput.Builder(REMOTE_INPUT_KEY).setLabel(getString(R.string.notif_pairing_remote_input_label)).build()
        val pi = PendingIntent.getForegroundService(
            this, REQ_REPLY,
            Intent(this, AdbPairingService::class.java).setAction(ACTION_REPLY).putExtra(EXTRA_PORT, port).apply { host?.let { putExtra(EXTRA_HOST, it) } },
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(null, getString(R.string.notif_pairing_action_enter_code), pi)
            .addRemoteInput(remoteInput)
            .build()
    }

    companion object {
        // "CV:" like every other tag, and so named in SetupJournalPolicy. The old bare tag was not on that list, so
        // no pairing line ever reached the always-on setup journal (BabApps item 92).
        const val TAG = "CV:AdbPairing"
        private val LOG = SetupTag.ADB_PAIRING

        /** Re-reads of the Wireless debugging setting while waiting, so a stuck wait shows what the phone said. */
        private val WAIT_HEARTBEATS_MS = longArrayOf(10_000L, 30_000L, 60_000L, 120_000L, 240_000L)
        private const val CHANNEL_ID = "adb_pairing"
        internal const val NOTIFICATION_ID = 4712
        private const val REQ_STOP = 2
        private const val REQ_REPLY = 1
        private const val REQ_TRY_AGAIN = 3
        private const val EXTRA_HOST = "host"
        private const val LOOPBACK_HOST = "127.0.0.1"

        /** True while an instance is alive: its notice (4712) is the service's own and is not taken down under it (N2-130). */
        @Volatile internal var active = false

        /** Tests only: a test that left the service "alive" must not keep a later test's notice 4712 from being taken down. */
        internal fun forgetForTest() { active = false }

        /** The discovery of the pairing service with Wireless debugging on gets the same cap as the wait for it (N2-070). */
        private const val DISCOVERY_CAP_MS = 5 * 60 * 1000L

        /** The one bounded connect that proves a pairing, never writing the switch (the 8 s of ConnectBeforeEnable). */
        private const val PROOF_CONNECT_BUDGET_MS = 8_000L
        private const val REMOTE_INPUT_KEY = "pairing_code"
        private const val EXTRA_PORT = "port"
        private const val ACTION_START = "start"
        private const val ACTION_REPLY = "reply"
        private const val ACTION_STOP = "stop"

        /** Safety cap on the "waiting for Wireless debugging" pre-state (5 minutes). */
        private const val WD_WAIT_TIMEOUT_MS = 5 * 60 * 1000L

        fun start(context: Context) {
            val intent = Intent(context, AdbPairingService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val outcome = com.baba.callvault.services.call.ForegroundStartGuard.attempt { context.startForegroundService(intent) }
                if (outcome is com.baba.callvault.services.call.ForegroundStartGuard.Outcome.Refused) {
                    val refusal: com.baba.callvault.utils.safelog.SafeLine =
                        com.baba.callvault.services.call.ForegroundStartGuard.describe("pairing start", outcome.cause, batteryExempt = false)
                    com.baba.callvault.integrations.adb.UsbDebuggingEvents.record(context, refusal)
                }
            } else {
                context.startService(intent)
            }
        }
    }
}
