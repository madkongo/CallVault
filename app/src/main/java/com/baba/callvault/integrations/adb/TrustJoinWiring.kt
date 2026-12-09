/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrustLines
import java.util.concurrent.atomic.AtomicBoolean

/**
 * BabApps #554: where the keep-alive service's Wi-Fi callbacks meet the one [TrustJoinRunner]. Each trigger runs on its own
 * short daemon thread; a second trigger while one runs is dropped with a TW_GATE line (the running one reads the same
 * network). The roam check compares the access point in memory before any thread or fork.
 */
object TrustJoinWiring {
    @Volatile private var runner: TrustJoinRunner? = null
    private val running = AtomicBoolean(false)

    private fun runner(context: Context): TrustJoinRunner =
        runner ?: synchronized(this) { runner ?: TrustJoinRunner(TrustJoinPortsReal(context)).also { runner = it } }

    /** A real join, after the settle delay (replaces the bare approve of the join for standalone). */
    fun join(context: Context) = start(context, TrustTrigger.JOIN)

    /** The recorder (re)connected while on Wi-Fi in standalone: a network joined while it was down is judged now. */
    fun connected(context: Context) {
        val prefs = com.baba.callvault.data.AppPreferences(context)
        if (prefs.getPrivilegedMode() != com.baba.callvault.data.PrivilegedMode.STANDALONE) return
        if (WifiState.of(context) != WifiState.CONNECTED) return
        start(context, TrustTrigger.CONNECT)
    }

    /** onCapabilitiesChanged: only a readable access point that differs from the one held is a roam (leave, then run). */
    fun capabilities(context: Context, bssid: String?) {
        if (runner(context).isRoam(bssid)) start(context, TrustTrigger.ROAM)
    }

    /** onLost: the kept access points are tried (R10); the next access point seen is a join's. */
    fun lost(context: Context) {
        runner(context).forgetHeld()
        start(context, TrustTrigger.LEAVE)
    }

    /**
     * The keep-alive tick: feeds the quirk detector and notes the boot the loopback listener is armed in (the (b) restart proof).
     * No fork: every read is the app's own.
     */
    fun tick(context: Context) {
        if (AdbShell.isLoopbackArmed(context)) com.baba.callvault.services.recording.ReadinessWifiWords.noteArmed(context)
        val wifi = WifiState.of(context)
        val wifiConnected = when (wifi) {
            WifiState.CONNECTED -> true
            WifiState.NOT_CONNECTED -> false
            else -> null
        }
        val wdOn = AdbShell.isWirelessDebuggingEnabled(context)
        if (WdKeptOffWifiQuirk.tick(FirstUnlock.bootCount(context), wdOn, wifiConnected, SystemClock.elapsedRealtime())) {
            val line = SafeLine.of(TrustLines.TW_QUIRK, Arg.count((WdKeptOffWifiQuirk.APART_MS / 1000).toInt()))
            SetupLog.w(SetupTag.ADB_SHELL, line)
            runCatching { TransportTimeline.event(context, line) }
        }
    }

    private fun start(context: Context, trigger: TrustTrigger) {
        val app = context.applicationContext
        if (!running.compareAndSet(false, true)) {
            log(app, SafeLine.of(TrustLines.TW_GATE, Arg.code(TrustGate.RUNNING)))
            return
        }
        val t = runCatching {
            Thread {
                try {
                    val r = runner(app)
                    if (trigger == TrustTrigger.LEAVE || trigger == TrustTrigger.ROAM) r.leave()
                    if (trigger != TrustTrigger.LEAVE) r.run(trigger)
                } catch (e: Throwable) {
                    log(app, SafeLine.of(TrustLines.TW_OUTCOME_NO_ID, Arg.failure(e)))
                } finally {
                    running.set(false)
                }
            }.apply { isDaemon = true; name = "cv-wifi-trust" }.also { it.start() }
        }
        if (t.isFailure) {
            running.set(false)
            log(app, SafeLine.of(TrustLines.TW_OUTCOME_NO_ID, Arg.failure(t.exceptionOrNull()!!)))
        }
    }

    private fun log(context: Context, line: SafeLine) {
        SetupLog.w(SetupTag.ADB_SHELL, line)
        runCatching { TransportTimeline.event(context, line) }
    }
}
