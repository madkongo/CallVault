/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines

/**
 * "Can our recorder be reached now?" (design W1-G04 §2, CH07). Reachable = a recorder binder is held ([RecorderConnection.isConnected])
 * AND it answers a ping within [PING_CAP_MS]. The ping transacts, so it runs through [BoundedCall] (its own short-lived worker, one in
 * flight): never on the main thread, and never under the heavy ADB lock (the G06-A lesson: `RecorderServerLauncher.dropDeadHeldBinder`
 * uses `isBinderAlive` there for that reason). A timeout, a busy slot (an earlier ping still hung) or a throw is a FAILED ping, logged.
 */
object RecorderReach {
    /** The design's probe bound (W1-G04 §1.3: each read 1.5 s). */
    const val PING_CAP_MS = 1_500L

    enum class Ping(val alive: Boolean, val text: String) {
        ALIVE(true, "the recorder answers a ping"),
        NO_BINDER(false, "no recorder binder is held"),
        DEAD(false, "the held recorder binder does not answer a ping"),
        TIMED_OUT(false, "the recorder did not answer a ping within ${PING_CAP_MS} ms"),
        BUSY(false, "an earlier ping of the recorder is still hung"),
        FAILED(false, "the ping of the recorder threw"),
    }

    /** Test seam: what a held binder answers to a ping. Production pings the binder itself. */
    @Volatile internal var pinger: (android.os.IBinder) -> Boolean = { it.pingBinder() }

    /** Blocking for at most [PING_CAP_MS]: off the main thread. [log] gets every failed ping (the callers pass the always-on log). */
    fun ping(log: (SafeLine) -> Unit = {}): Ping {
        // No binder is a fact, not a failed ping: the caller's own line says it (no line per look while the recorder is down).
        val binder = RecorderConnection.service?.asBinder() ?: return Ping.NO_BINDER
        val result: Ping = when (val r = BoundedCall.run(BoundedName.RECORDER_PING, PING_CAP_MS, log) { pinger(binder) }) {
            is BoundedResult.Done -> if (r.value) Ping.ALIVE else Ping.DEAD
            BoundedResult.TimedOut -> Ping.TIMED_OUT
            BoundedResult.Busy -> Ping.BUSY
            is BoundedResult.Threw, BoundedResult.NoValue -> Ping.FAILED
        }
        val boundMs: Long = PING_CAP_MS
        if (!result.alive) log(if (result == Ping.TIMED_OUT) SafeLine.of(MiscLines.RR_PING_BOUND, Arg.code(result), Arg.ms(boundMs)) else SafeLine.of(MiscLines.RR_PING, Arg.code(result)))
        return result
    }

}
