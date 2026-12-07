/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Service
import android.content.Context
import android.content.Intent
import com.baba.callvault.integrations.adb.SwitchLog
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.call.ForegroundStartGuard
import com.baba.callvault.system.diagnostics.RecorderLogMarkers
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines
import java.util.concurrent.atomic.AtomicInteger

/**
 * Stopping the keep-alive (BabApps #531).
 *
 * Android kills the app when a service started with startForegroundService() is brought down before it has called
 * startForeground() ("Bringing down service while still waiting for start foreground", then
 * ForegroundServiceDidNotStartInTimeException). A bare stopService does exactly that when it lands between the start and the
 * service's onStartCommand. Seen on the OP9 (2026-12-07, twice in two tries): a mode switch whose target did not come up started
 * the keep-alive at its end, and the restore stopped it 10 ms later.
 *
 * So a stop goes to a running or starting keep-alive as [ACTION_STOP], through startService. Android delivers start commands in
 * order, so every earlier start has had its startForeground (first thing in onStartCommand, #505) before the stop is handled,
 * and the stop ends only its own start id: a start queued after it keeps the service.
 */
internal object KeepAliveStop {

    private const val TAG = RecorderLogMarkers.KEEP_ALIVE_TAG

    const val ACTION_STOP = "com.baba.callvault.KEEP_ALIVE_STOP"

    /**
     * Foreground starts sent by [DaemonKeepAliveService.startOnce] whose onStartCommand has not run yet. Errs high: a start from
     * elsewhere (the down notice's Restart, a sticky restart) settles one it did not add, clamped at zero, and the instance is then
     * alive, so `isRunning` covers it. Too high only costs a stop action instead of a plain stopService, never a crash.
     */
    private val owedForegroundStarts = AtomicInteger(0)

    fun owe() {
        owedForegroundStarts.incrementAndGet()
    }

    fun settle() {
        owedForegroundStarts.updateAndGet { if (it > 0) it - 1 else 0 }
    }

    fun foregroundStartOwed(): Boolean = owedForegroundStarts.get() > 0

    fun resetForTest() = owedForegroundStarts.set(0)

    /**
     * Called by onStartCommand right after its startForeground. True when this was the stop action: the service has asked to stop
     * for its own start id only, and the caller returns at once. Otherwise the start it delivered is no longer owed.
     */
    fun onStartCommand(service: Service, intent: Intent?, startId: Int): Boolean {
        if (intent?.action != ACTION_STOP) {
            settle()
            return false
        }
        val stopped = service.stopSelfResult(startId)
        SwitchLog.line(service.applicationContext, SafeLine.of(KeepAliveLines.ST_STOP_HANDLED, Arg.seq(startId), Arg.flag(stopped)))
        return true
    }

    /** [DaemonKeepAliveService.stop]: the relaunch hook, the retry, the down notice and the backup alarm first, then the stop. */
    fun stop(context: Context) {
        // Clear the relaunch hook FIRST, and synchronously.
        //
        // Stopping only *asks*; the service keeps running until the framework delivers onDestroy, and that is where the hook used
        // to be cleared. In the window between the two, a binder death still triggers an immediate relaunch — and a mode switch
        // produces exactly that death, on purpose, one line later.
        //
        // Measured on the OP9 switching into Shizuku mode: the death signal fired at 11:46:49.893, 46 ms BEFORE "Privileged mode
        // is now SHIZUKU", the keep-alive relaunched our ADB daemon, and that daemon's killStaleRecorders then killed the Shizuku
        // service that had just started. The phone settled in Shizuku mode being served by our own ADB daemon — a wrong host,
        // silently, with every layer reporting success.
        RecorderConnection.onDeath = null
        // A retry queued earlier must not bring back a keep-alive that was stopped on purpose (review R3).
        runCatching { KeepAliveRetry.cancel(context) }
        // Stopped on purpose: the down notice goes with it (G07 §2.1).
        val app = context.applicationContext ?: context
        KeepAliveStartLog.worker { KeepAliveDownNotice.clear(app) }
        // The backup alarm is cancelled here only, never by onDestroy (#362).
        KeepAliveBackupAlarm.cancelAsync(app)
        send(context, DaemonKeepAliveService.isRunning)
    }

    /**
     * Running or owed: the stop action. Neither: no start can owe startForeground, so stopService is safe and nothing is created
     * just to be stopped.
     */
    private fun send(context: Context, running: Boolean) {
        val owed = foregroundStartOwed()
        if (!running && !owed) {
            AppLogger.i(TAG, SafeLine.of(KeepAliveLines.ST_STOP_PLAIN).render())
            runCatching { context.stopService(Intent(context, DaemonKeepAliveService::class.java)) }
            return
        }
        val sent = ForegroundStartGuard.attempt {
            context.startService(Intent(context, DaemonKeepAliveService::class.java).setAction(ACTION_STOP))
        }
        if (sent is ForegroundStartGuard.Outcome.Refused) {
            // Refused only when Android holds no start for the service (a background start of a stopped service), so none can owe
            // startForeground: stopService is safe here.
            SwitchLog.line(context, SafeLine.of(KeepAliveLines.ST_STOP_ACTION_REFUSED, Arg.cls(sent.cause)))
            runCatching { context.stopService(Intent(context, DaemonKeepAliveService::class.java)) }
            return
        }
        SwitchLog.line(context, SafeLine.of(KeepAliveLines.ST_STOP_ACTION, Arg.flag(running), Arg.flag(owed)))
    }
}
