/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import java.util.concurrent.atomic.AtomicBoolean

/** What the keep-alive does after a recorder death (see [ShizukuHostProbe.onRecorderDeath]). */
internal enum class DeathAction { RELAUNCH, OWN_RETIRE_REBINDS }

/** Whether the keep-alive's own Shizuku rebind started: the receiving end of the retire's hand-off. */
internal enum class RebindStart { STARTED, GATE_REFUSED, SHIZUKU_NOT_READY, SERVICE_DESTROYED, MODE_CHANGED }

/**
 * The retire's hand-off to the keep-alive's rebind, with its outcome made visible (G05-D r1). The first attempt is paced; a gate that
 * refuses it gets one forced attempt (the retire is a deliberate event, not a loop; a rebind already in flight refuses that too, and
 * that rebind brings the recorder). Anything that still did not start is said in the always-on log: nothing else tells the owner that
 * the recorder waits for the next tick.
 */
internal object RetireRebind {
    fun run(attempt: (force: Boolean) -> RebindStart) {
        var started = attempt(false)
        if (started == RebindStart.GATE_REFUSED) started = attempt(true)
        reportNotStarted(started)
    }

    fun reportNotStarted(why: RebindStart) {
        if (why == RebindStart.STARTED) return
        SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.PROBE_REBIND_NOT_STARTED, Arg.code(why)))
    }
}

/** The keep-alive's tick guard around the probe: at most one in flight, Shizuku mode only, and a worker that never dies silently. */
internal class ShizukuProbeTick(private val probe: ShizukuHostProbe = ShizukuHostProbe.shared) {
    private val inFlight = AtomicBoolean(false)

    /** True when the caller must now run [run] (or [abandon] when it cannot be posted). */
    fun tryBegin(alive: Boolean, usesAdb: Boolean, hasHost: Boolean): Boolean {
        if (!alive || usesAdb || !hasHost) return false
        return inFlight.compareAndSet(false, true)
    }

    fun abandon() = inFlight.set(false)

    /** On the probe's worker. A throw is told once per down period ([ShizukuHostProbe.onWorkerFailed]); the slot is always freed. */
    fun run(env: ProbeEnv, host: IRecorderService) {
        try {
            probe.probeOnce(env, host)
        } catch (t: Throwable) {
            probe.onWorkerFailed(t)
        } finally {
            inFlight.set(false)
        }
    }
}
