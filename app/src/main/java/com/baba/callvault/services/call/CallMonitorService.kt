/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import com.baba.callvault.services.recording.ForegroundNoticeChannel
import com.baba.callvault.services.recording.SharedStatusNotice
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import com.baba.callvault.R
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.services.recording.ReadinessNoticeText
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.utils.AppLogger

/**
 * Short-lived, post-reboot foreground service that holds a LIVE telephony call-state listener so the
 * first call(s) after a reboot are detected promptly.
 *
 * **Why this exists.** Call detection normally rides the static [PhoneStateReceiver]
 * `PHONE_STATE` broadcast. On the first call after a reboot, the freshly-booted, overloaded system
 * delivers that broadcast ~9s late — after the call has already ended — so the call is missed
 * (confirmed via the framework's own IMS logs vs. the app's broadcast time). A registered
 * [TelephonyCallback]/[PhoneStateListener] is delivered straight from the telephony service over
 * binder and is NOT stuck behind the post-boot broadcast queue, so it fires in real time.
 *
 * **Bounded by design.** Keeping a registered listener requires the process alive, which on modern
 * Android means a foreground service + notification. In steady state the broadcast is reliable (cold
 * app starts still record fine), so we only need this during the post-boot window: the service runs
 * for [WINDOW_MS] after boot and then stops, so there is no permanent notification.
 *
 * **Authority hand-off.** While this service is listening ([isListening] = true) it is the
 * authoritative call-state source; [PhoneStateReceiver] defers to it (ignores the often-delayed
 * broadcast) to avoid double-handling and stale late-broadcast sessions. The listener forwards STATE
 * only (no number); the number is reconciled exactly as it already is for a number-less start — via
 * the end-of-call CallLog lookup in the recording service.
 */
class CallMonitorService : Service() {

    private val telephonyManager: TelephonyManager? by lazy { getSystemService(TelephonyManager::class.java) }

    /** The currently-registered listener: a [TelephonyCallback] (API 31+) or [PhoneStateListener] (API 30). */
    private var registeredListener: Any? = null

    private val stopHandler = Handler(Looper.getMainLooper())
    private val windowElapsed = object : Runnable {
        override fun run() {
            // Don't pull the only authoritative call-state source out from under an in-progress call;
            // re-arm a short extension and re-check instead.
            if (isCallActive()) {
                AppLogger.i(TAG, "Call-monitor window elapsed but a call is active; deferring stop")
                stopHandler.postDelayed(this, WINDOW_EXTENSION_MS)
                return
            }
            AppLogger.i(TAG, "Post-boot call-monitor window elapsed; stopping live listener")
            stopSelf()
        }
    }

    // Detection (the listener) is ready instantly, but the privileged audio daemon takes ~10-15s to
    // cold-start after a reboot — until then a call is detected but CAN'T be recorded. We poll the
    // daemon's connection state and flip the notification between "starting up" and "ready" so it stays
    // accurate for the whole window (including if the daemon later dies), telling the user when a call
    // will actually be captured.
    private val readinessHandler = Handler(Looper.getMainLooper())
    private var lastReadyState: Boolean? = null
    private val readinessPoll = object : Runnable {
        override fun run() {
            val ready = RecorderConnection.isConnected
            if (ready != lastReadyState) {
                lastReadyState = ready
                updateNotification(ready)
                AppLogger.i(TAG, "Recording readiness changed: ready=$ready")
            }
            readinessHandler.postDelayed(this, READINESS_POLL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureOwnChannel()
    }

    /**
     * Creates this service's channel, or re-states it: idempotent, and it keeps whatever the user set on it. Run again
     * before each foreground post of its own notice, since a channel can be deleted while the service lives, and a
     * foreground notice on a missing channel crashes the app (review N22).
     */
    private fun ensureOwnChannel() {
        runCatching {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.notif_readiness_channel), NotificationManager.IMPORTANCE_MIN).apply {
                    setSound(null, null)
                    setShowBadge(false)
                },
            )
        }.onFailure { AppLogger.e(TAG, "Could not create the readiness notification channel: ${it.javaClass.simpleName}: ${it.message}") }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startedForeground = runCatching {
            // Same shared notification as the keep-alive: if a call is being recorded, keep showing it, unless its
            // channel is missing (it would crash the app; review N22): then this service's own notice.
            startForeground(
                NOTIF_ID,
                ForegroundNoticeChannel.noticeForStart(applicationContext, buildNotification(RecorderConnection.isConnected), ::ensureOwnChannel),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        }.onFailure { AppLogger.e(TAG, "startForeground failed", it) }.isSuccess
        // A foreground service that can't enter the foreground will be ANR'd/killed on modern Android —
        // bail out cleanly rather than run illegally.
        if (!startedForeground) {
            AppLogger.e(TAG, "Cannot run CallMonitorService without foreground; stopping")
            stopSelf()
            return START_NOT_STICKY
        }

        registerListener()

        // Continuously track daemon readiness so the notification stays accurate for the whole window.
        lastReadyState = null
        readinessHandler.removeCallbacks(readinessPoll)
        readinessHandler.post(readinessPoll)

        // (Re)arm the bounded window. START_STICKY may re-deliver with a null intent after a kill;
        // re-arming keeps the listener alive for a fresh window in that case.
        stopHandler.removeCallbacks(windowElapsed)
        stopHandler.postDelayed(windowElapsed, WINDOW_MS)

        return START_STICKY
    }

    private fun updateNotification(ready: Boolean) {
        // A recorded call owns the shared notification; "Ready" would replace its controls. See [SharedStatusNotice].
        if (SharedStatusNotice.isHeldByRecording) return
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(ready))
        }.onFailure { AppLogger.w(TAG, "Failed to update monitor notification: ${it.message}") }
    }

    /** Its notification text follows the app's language, not only the phone's (BabApps item 123). */
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(LocalizedContext.of(newBase))

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        // Detach (do NOT remove) the SHARED readiness notification so DaemonKeepAliveService's permanent
        // one survives this transient post-boot service ending — they share NOTIF_ID + channel so the user
        // only ever sees ONE readiness notification.
        runCatching { stopForeground(STOP_FOREGROUND_DETACH) }
        stopHandler.removeCallbacks(windowElapsed)
        readinessHandler.removeCallbacks(readinessPoll)
        unregisterListener()
        super.onDestroy()
    }

    /** Registers the live call-state listener (idempotent). Requires READ_PHONE_STATE; logs and no-ops if denied. */
    private fun registerListener() {
        if (registeredListener != null) return
        // A fresh window: neither stream's count means anything until each has seen IDLE (#265, L1).
        BroadcastEpisodes.process.reset()
        val tm = telephonyManager ?: run {
            AppLogger.w(TAG, "TelephonyManager unavailable; cannot register live call listener")
            return
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val callback = CallStateCallback()
                tm.registerTelephonyCallback(mainExecutor, callback)
                registeredListener = callback
            } else {
                val listener = LegacyCallStateListener()
                @Suppress("DEPRECATION")
                tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                registeredListener = listener
            }
        }.onFailure {
            AppLogger.e(TAG, "Failed to register live call listener (READ_PHONE_STATE missing?)", it)
            com.baba.callvault.services.recording.CallListenerLines.failed(applicationContext, it)
            return
        }
        isListening = true
        AppLogger.i(TAG, "Live call-state listener registered for the post-boot window")
        com.baba.callvault.services.recording.CallListenerLines.registered(applicationContext)
    }

    private fun unregisterListener() {
        val tm = telephonyManager
        val listener = registeredListener
        registeredListener = null
        if (tm != null && listener != null) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && listener is TelephonyCallback) {
                    tm.unregisterTelephonyCallback(listener)
                } else if (listener is PhoneStateListener) {
                    @Suppress("DEPRECATION")
                    tm.listen(listener, PhoneStateListener.LISTEN_NONE)
                }
            }.onFailure { AppLogger.w(TAG, "Failed to unregister live call listener: ${it.message}") }
        }
        // Flip the authority flag only AFTER the listener is actually torn down, so PhoneStateReceiver
        // never resumes the broadcast path while the live listener is still firing (no double-handling).
        isListening = false
        // The plain broadcast path is authoritative again; the episode counts end with the window (#265).
        BroadcastEpisodes.process.reset()
    }

    /** Whether the telephony service currently reports an active (non-idle) call. */
    private fun isCallActive(): Boolean =
        runCatching {
            (telephonyManager?.callState ?: TelephonyManager.CALL_STATE_IDLE) != TelephonyManager.CALL_STATE_IDLE
        }.getOrDefault(false)

    /** Maps a [TelephonyManager] call-state int to the broadcast's EXTRA_STATE string and feeds the session manager. */
    private fun forwardState(state: Int) {
        val stateString = when (state) {
            TelephonyManager.CALL_STATE_RINGING  -> TelephonyManager.EXTRA_STATE_RINGING
            TelephonyManager.CALL_STATE_OFFHOOK  -> TelephonyManager.EXTRA_STATE_OFFHOOK
            TelephonyManager.CALL_STATE_IDLE     -> TelephonyManager.EXTRA_STATE_IDLE
            else -> return
        }
        AppLogger.i(TAG, "Live telephony callback: state=$stateString -> forwarding to CallSessionManager")
        // Counted before the forward, so a broadcast arriving next is judged against this state (#265).
        BroadcastEpisodes.process.onListener(state, android.os.SystemClock.elapsedRealtime())
        // STATE only (no number); the number is reconciled via the end-of-call CallLog lookup, exactly
        // as in the existing number-less start path.
        CallSessionManager.getInstance(this).handlePhoneState(stateString, null)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private inner class CallStateCallback : TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) = forwardState(state)
    }

    @Suppress("DEPRECATION")
    private inner class LegacyCallStateListener : PhoneStateListener() {
        override fun onCallStateChanged(state: Int, phoneNumber: String?) = forwardState(state)
    }

    private fun buildNotification(ready: Boolean): Notification {
        val notice = ReadinessNoticeText.current(this, ready)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(ReadinessNoticeText.title(notice)))
            .setContentText(getString(ReadinessNoticeText.textNow(this, notice)))
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private const val TAG = "CV:CallMonitorService"
        // Shares the SINGLE readiness notification with DaemonKeepAliveService (same channel + id) so this
        // transient post-boot monitor never adds a duplicate "starting up / ready" notification. Detached
        // (not removed) in onDestroy so the permanent keep-alive notification outlives this service.
        private const val CHANNEL_ID = "recorder_keepalive"
        private const val NOTIF_ID = SharedStatusNotice.ID

        /** How long after boot the live listener stays registered before the broadcast path takes over. */
        private const val WINDOW_MS = 10 * 60 * 1000L

        /** If the window elapses mid-call, defer the stop by this much and re-check. */
        private const val WINDOW_EXTENSION_MS = 60 * 1000L

        /** How often to poll the daemon's connection state to flip the notification to "ready". */
        private const val READINESS_POLL_MS = 1500L

        /**
         * True while the live listener is registered and authoritative. [PhoneStateReceiver] reads this
         * to defer to the listener (ignore the delayed broadcast) during the post-boot window.
         */
        @Volatile
        @JvmStatic
        var isListening: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, CallMonitorService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
