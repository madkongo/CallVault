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
import java.util.concurrent.atomic.AtomicInteger

/**
 * BabApps #554: where the keep-alive service's Wi-Fi callbacks meet the one [TrustJoinRunner]. Every run happens on ONE worker
 * thread (`cv-wifi-trust`, a single-thread executor that ends when idle): the callbacks only swap an atomic, check the throttle and
 * queue a trigger, so they never wait on a run (H-1) and never touch the disk. A trigger already queued is not queued twice;
 * dropped and throttled triggers are counted and said on the worker, at its next task.
 */
object TrustJoinWiring {
    @Volatile private var runner: TrustJoinRunner? = null
    private val held = HeldAccessPoint()
    private val throttle = TrustTriggerThrottle()
    private val queued = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<TrustTrigger, Boolean>())
    private val dropped = AtomicInteger(0)
    private val throttled = AtomicInteger(0)

    private val worker: java.util.concurrent.ThreadPoolExecutor by lazy {
        java.util.concurrent.ThreadPoolExecutor(
            1, 1, IDLE_MS, java.util.concurrent.TimeUnit.MILLISECONDS, java.util.concurrent.LinkedBlockingQueue(QUEUE_MAX),
        ) { r -> Thread(r, "cv-wifi-trust").apply { isDaemon = true } }.apply { allowCoreThreadTimeOut(true) }
    }

    /** Built on the worker (prefs are read there, never on a callback thread). */
    private fun runner(context: Context): TrustJoinRunner =
        runner ?: synchronized(this) { runner ?: TrustJoinRunner(TrustJoinPortsReal(context), held).also { runner = it } }

    /** A real join, after the settle delay (replaces the bare approve of the join for standalone). */
    fun join(context: Context) = start(context, TrustTrigger.JOIN)

    /** The recorder (re)connected while on Wi-Fi in standalone: a network joined while it was down is judged now (spaced, M-7). */
    fun connected(context: Context) {
        val prefs = com.baba.callvault.data.AppPreferences(context)
        if (prefs.getPrivilegedMode() != com.baba.callvault.data.PrivilegedMode.STANDALONE) return
        if (WifiState.of(context) != WifiState.CONNECTED) return
        if (!throttle.allow(TrustTrigger.CONNECT, SystemClock.elapsedRealtime())) { throttled.incrementAndGet(); return }
        start(context, TrustTrigger.CONNECT)
    }

    /** onCapabilitiesChanged: only a readable access point that differs from the one held is a roam (leave, then run); spaced (M-7). */
    fun capabilities(context: Context, bssid: String?) {
        val from = held.roamFrom(bssid) ?: return
        if (!throttle.allow(TrustTrigger.ROAM, SystemClock.elapsedRealtime(), from = from, to = bssid?.lowercase())) {
            throttled.incrementAndGet()
            return
        }
        start(context, TrustTrigger.ROAM)
    }

    /** onLost: the kept access points are tried (R10); the next access point seen is a join's. */
    fun lost(context: Context) {
        held.forget()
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
        if (!queued.add(trigger)) { dropped.incrementAndGet(); return } // the same trigger is already waiting: it reads the same network
        val task = Runnable {
            queued.remove(trigger)
            sayDrops(app)
            try {
                val r = runner(app)
                if (trigger == TrustTrigger.LEAVE || trigger == TrustTrigger.ROAM) r.leave()
                if (trigger != TrustTrigger.LEAVE) r.run(trigger)
            } catch (e: Throwable) {
                log(app, SafeLine.of(TrustLines.TW_OUTCOME_NO_ID, Arg.failure(e)))
            }
        }
        val queuedOk = runCatching { worker.execute(task) }
        if (queuedOk.isFailure) {
            queued.remove(trigger)
            dropped.incrementAndGet()
            log(app, SafeLine.of(TrustLines.TW_OUTCOME_NO_ID, Arg.failure(queuedOk.exceptionOrNull()!!)))
        }
    }

    /** On the worker: the triggers a callback could not queue (already queued, queue full) or the throttle held, said once. */
    private fun sayDrops(context: Context) {
        if (dropped.getAndSet(0) > 0) log(context, SafeLine.of(TrustLines.TW_GATE, Arg.code(TrustGate.RUNNING)))
        if (throttled.getAndSet(0) > 0) log(context, SafeLine.of(TrustLines.TW_GATE, Arg.code(TrustGate.THROTTLED)))
    }

    private fun log(context: Context, line: SafeLine) {
        SetupLog.w(SetupTag.ADB_SHELL, line)
        runCatching { TransportTimeline.event(context, line) }
    }

    /** The worker ends when idle this long; the next trigger starts it again. */
    private const val IDLE_MS = 30_000L

    /** JOIN, CONNECT, ROAM and LEAVE at most once each, plus one: a fuller queue means triggers are piling up, and they read the same network. */
    private const val QUEUE_MAX = 5
}
