/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.os.RemoteException
import android.os.SystemClock
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.ProbeEnv
import com.baba.callvault.server.ProbeRetire
import com.baba.callvault.server.ProbeTrip
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.RetireLedger
import com.baba.callvault.server.ShizukuHostProbe
import com.baba.callvault.system.storage.repair.CaptureClock
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag

/**
 * The keep-alive's side of the Shizuku host probe (W3-G05 §14.6): the real clock, the real boot count, the bounded
 * `isRecording()` round trip and the retire under the Shizuku lock. [rewarm] is the keep-alive's own rebind, called after a retire.
 */
internal class ShizukuProbeEnv(
    private val context: Context,
    private val teardownMs: Long = RecorderBackend.TEARDOWN_TIMEOUT_MS,
    private val rewarm: () -> Unit,
) : ProbeEnv {

    private val savedLedger: RetireLedger by lazy { PrefsRetireLedger(context) }

    override fun nowMs(): Long = SystemClock.elapsedRealtime()

    /** Read once per process, like the capture clock; -1 when it cannot be read, which means no retire this process. */
    override fun bootCount(): Int = CaptureClock.cachedBootCount() ?: CaptureClock.bootCount(context)

    override fun ledger(): RetireLedger = savedLedger

    /** Unreadable counts as a call: the probe never retires on a guess. */
    override fun callActive(): Boolean = runCatching { CallActivity.isActive(context) }.getOrDefault(true)

    override fun pings(host: IRecorderService): Boolean = runCatching { host.asBinder().pingBinder() }.getOrDefault(false)

    /**
     * One `isRecording()`, bounded at [ShizukuHostProbe.ROUND_TRIP_CAP_MS], at most one in flight. A `DeadObjectException` or other
     * `RemoteException` is a definitive failure; a timeout, a busy slot and any other throw are UNKNOWN. The throw is caught inside the
     * bounded work, so the shared bounded-call line (which has no once-per-period rule) never repeats once a tick; the probe says it once.
     */
    override fun roundTrip(host: IRecorderService): ProbeTrip {
        val result = BoundedCall.run(
            BoundedName.PROBE_ISREC, ShizukuHostProbe.ROUND_TRIP_CAP_MS, log = { SetupLog.w(SetupTag.RECORDER_BACKEND, it) },
        ) {
            try {
                ProbeTrip.Answered(host.isRecording)
            } catch (e: RemoteException) {
                ProbeTrip.Failed(e)
            } catch (e: RuntimeException) {
                ProbeTrip.Unknown
            }
        }
        return (result as? BoundedResult.Done)?.value ?: ProbeTrip.Unknown
    }

    override fun retire(host: IRecorderService, beforeDestroy: () -> Boolean): ProbeRetire =
        RecorderBackend.retireProbedHost(context, host, teardownMs, beforeDestroy)

    override fun rewarm() = rewarm.invoke()
}

/** The probe's retire count for one boot, in a private preferences file; `commit()` so the write has reached storage before the destroy. */
internal class PrefsRetireLedger(context: Context) : RetireLedger {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun count(boot: Int): Int =
        if (prefs.getInt(KEY_BOOT, NO_BOOT) == boot) prefs.getInt(KEY_COUNT, 0) else 0

    override fun record(boot: Int): Boolean {
        val next = count(boot) + 1
        return runCatching { prefs.edit().putInt(KEY_BOOT, boot).putInt(KEY_COUNT, next).commit() }.getOrDefault(false)
    }

    private companion object {
        const val FILE = "shizuku_host_probe"
        const val KEY_BOOT = "boot"
        const val KEY_COUNT = "retires"
        const val NO_BOOT = -2
    }
}
