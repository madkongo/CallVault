/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.services.recording.CallActivity
import com.baba.callvault.system.diagnostics.CallEndLog

/**
 * The updater's call gate (W3-G17 2.2, #150): whether an INSTALL step may go on. Wider than [CallInProgressGate] on purpose: a
 * false "call" costs one deferral and a notice, a false "free" kills a recording. [CallActivity] adds what the narrow gate
 * misses (Telecom in-call, a managed call, an app call still ringing, our own recording notice held).
 *
 * Used by every site that installs or lets the installer proceed. [UpdateReadyNotice] keeps the narrow gate: it only posts a
 * notice, and a wrong "call" there would hold the notice back until the next call ends (W3-G17 14.5).
 */
object UpdateCallGate {

    /** What the gate read. [UNKNOWN] is a read that threw: callers that must not install treat it like [UP]. */
    enum class Verdict { FREE, UP, UNKNOWN }

    /** Test seam: replaces both reads. Cleared by SharedStateReset.resetAll. */
    @Volatile
    internal var readerOverride: ((Context) -> Verdict)? = null

    internal fun resetForTest() {
        readerOverride = null
    }

    /** The pure rule: the narrow gate must say free and [CallActivity] must say no call. */
    internal fun decide(narrowFree: Boolean, activityActive: Boolean): Verdict =
        if (narrowFree && !activityActive) Verdict.FREE else Verdict.UP

    /**
     * Binder reads: never on the main looper. A throw out of either read is UNKNOWN. Each helper already maps its own failures, so
     * a total failure of every input reads FREE (the existing fail-open); the host-side spare is the second layer (W3-G17 6.2).
     */
    fun read(context: Context, what: String = "the update install"): Verdict {
        readerOverride?.let { return runCatching { it(context) }.getOrDefault(Verdict.UNKNOWN) }
        return runCatching {
            val narrowFree = CallInProgressGate.mayInstall(context, what)
            decide(narrowFree, narrowFree && CallActivity.isActive(context))
        }.getOrDefault(Verdict.UNKNOWN)
    }

    /** True only when the read says FREE: an unknown read does not let an install go on. */
    fun callFree(context: Context, what: String = "the update install"): Boolean = read(context, what) == Verdict.FREE

    /**
     * [read] under a deadline, for the sites that must answer within a broadcast's budget or a tap (W3-G17 2.4): the read runs on
     * its own bounded thread under [name]; a timeout, a busy slot or a throw is [Verdict.UNKNOWN]. Never on the main looper.
     */
    internal fun readBounded(context: Context, name: BoundedName, capMs: Long): Verdict =
        when (val r = BoundedCall.run(name, capMs, log = { CallEndLog.record(context, it) }) { read(context) }) {
            is BoundedResult.Done -> r.value
            else -> Verdict.UNKNOWN
        }

    /** The wait the receiver and the confirm trampoline give the gate: inside the broadcast's 10 s. */
    const val BOUND_MS = 8_000L
}
