/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.baba.callvault.R
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import com.baba.callvault.system.health.SilentFailureNotifier

/**
 * Short-lived foreground service that runs [AdbShell.ensureConnected] on the IO thread after boot.
 * It re-enables Wireless debugging (if the OEM turned it off) then reconnects ADB so recording
 * works hands-free. Stops itself as soon as the connection attempt completes.
 *
 * Mirrors the notification/foreground pattern of [com.baba.callvault.integrations.adb.AdbPairingService].
 */
class AdbConnectionService : Service() {

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_startup_channel),
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                setSound(null, null)
                setShowBadge(false)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        runCatching {
            startForeground(
                NOTIF_ID,
                buildNotification(getString(R.string.notif_startup_preparing)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        }.onFailure {
            SetupLog.e(SetupTag.ADB_CONNECTION_SERVICE, SafeLine.of(SetupLines.BOOT_SVC_FOREGROUND_FAILED), it)
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, buildNotification(getString(R.string.notif_startup_preparing)))
        }

        // BOOT_COMPLETED starts this service, so its start is the clock of the boot grace (audit #13).
        val bootCompletedAtMs = android.os.SystemClock.elapsedRealtime()
        CoroutineScope(Dispatchers.IO).launch {
            // Always bring up the persistent recorder daemon on boot so calls record hands-free.
            // ensureServerRunning (transiently) enables Wireless debugging, launches the daemon, waits
            // for its binder, then turns WD back OFF — it internally ensures the ADB connection, so no
            // separate ensureConnected is needed.
            // G04-E (#124): "only during calls" starts the recorder with a call, never at boot (its enable would be refused by the mode's gate anyway).
            val started = !com.baba.callvault.integrations.adb.DuringCallsWd.isActive(applicationContext) &&
                runCatching { RecorderBackend.ensureRunning(applicationContext) }.getOrDefault(false)
            SetupLog.i(SetupTag.ADB_CONNECTION_SERVICE, SafeLine.of(SetupLines.BOOT_SVC_CONNECTED, Arg.flag(started)))

            // The one place this failure is genuinely invisible. Off Wi-Fi after a reboot the ADB
            // listener cannot be re-armed, so `started` is false and, until now, the entire user-facing
            // consequence was this log line — the next thing that happened was a call not being
            // recorded. Warned here and nowhere else: with the app open the status card already says
            // it, and two mouths saying the same thing is how a warning becomes noise.
            if (started) {
                DeferredBootAlert.shared.cancel()
                SilentFailureNotifier.clearRecorderUnavailable(applicationContext)
            } else {
                // Wi-Fi is often still associating this soon after boot, and its join relaunches the recorder by itself
                // (C48): no alert for NO_WIFI inside the grace. The keep-alive tick posts it if the recorder is still down
                // when the grace is over (audit #13, C48c). Any other reason alerts at once, as before.
                val reason = BootDownReason.of(
                    com.baba.callvault.integrations.adb.WifiState.of(applicationContext),
                    shizukuMode = runCatching { com.baba.callvault.data.AppPreferences(applicationContext).getPrivilegedMode().needsShizuku }.getOrDefault(false),
                )
                val sinceBoot = android.os.SystemClock.elapsedRealtime() - bootCompletedAtMs
                when (BootAlertPolicy.decide(reason, sinceBoot)) {
                    BootAlertPolicy.Action.POST -> {
                        DeferredBootAlert.shared.cancel()
                        SilentFailureNotifier.warnRecorderDownNow(applicationContext, com.baba.callvault.services.recording.DownSource.BOOT)
                    }
                    BootAlertPolicy.Action.DEFER -> {
                        DeferredBootAlert.shared.defer(bootCompletedAtMs)
                        val held = SafeLine.of(
                            SetupLines.BOOT_SVC_ALERT_HELD, Arg.code(reason), Arg.seconds(sinceBoot / 1000), Arg.seconds(BootAlertPolicy.BOOT_GRACE_MS / 1000),
                        )
                        SetupLog.i(SetupTag.ADB_CONNECTION_SERVICE, held)
                        runCatching { com.baba.callvault.integrations.adb.UsbDebuggingEvents.record(applicationContext, held) }
                    }
                }
            }
            // Boot is the reliable moment for this. A phone that has not been opened in months is
            // exactly the case worth catching, and it still reboots.
            SilentFailureNotifier.checkSyncHealth(applicationContext)

            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }

        return START_NOT_STICKY
    }

    /** Its notification text follows the app's language, not only the phone's (BabApps item 123). */
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(LocalizedContext.of(newBase))

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(text: String): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(text)
            .build()

    companion object {
        private const val CHANNEL_ID = "adb_boot"
        internal const val NOTIF_ID = 4713

        fun start(context: Context) {
            val intent = Intent(context, AdbConnectionService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
