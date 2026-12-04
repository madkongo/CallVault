/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.CallHoldProbe
import com.baba.callvault.services.recording.CallStateDump

/**
 * Whether a window of the call may count toward a far-side verdict (design W5-G02-D3 §2.1, r5 H1): only while the call is ACTIVE (answered) and not held.
 * A far channel at exact zero while the call is still ringing, or while the far party holds, is an ordinary call, not a lost far side.
 */
internal object CallCountability {

    private const val READ_CAP_MS = 3_000L

    /**
     * True: ACTIVE and not held, the window counts. False: dialling, ringing, held, or no call at all, it does not. Null: the state cannot be read
     * (no recorder, no parse, every slot idle which a managed call never is): the window counts and the caller says so (§6.1).
     */
    fun countsFrom(dump: String?): Boolean? {
        val phones = CallStateDump.parse(dump) ?: return null
        if (phones.all { it.fg == CallStateDump.IDLE && it.bg == CallStateDump.IDLE }) return null
        if (CallHoldProbe.heldFrom(dump) == true) return false
        return phones.any { it.fg == CallStateDump.ACTIVE }
    }

    /** The real read: one bounded `call_state` dump from the recorder, under its OWN bounded name: it never shares a slot with the #416/#400 hold sampler (r6 R2-H1). Blocking: `cv-route` only. */
    fun read(): Boolean? {
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) } ?: return null
        val outcome = BoundedCall.run(BoundedName.CALL_COUNT_READ, READ_CAP_MS) { recorder.diagnosticDump("call_state", null) }
        return countsFrom((outcome as? BoundedResult.Done)?.value)
    }
}

/**
 * Turns the meter's raw far runs (counted from the stream's start) into COUNTED runs: a run counts from the last moment the call was seen not counting (ringing or held),
 * never from before it. The state is read on demand, only while a run has reached [SwitchThresholds.LOST_FAR_MS], at most once per [READ_EVERY_MS] (§2.1: zero reads on a normal call).
 * A call state that cannot be read passes the raw run through. Used on `cv-route` only.
 */
internal class CountedRuns(private val reader: () -> Boolean?) {
    private var notCountingAtMs: Long? = null
    private var lastReadAtMs: Long? = null

    /** Reads the call state when some run has reached the lost-far bound; [raw] are the runs about to be judged. */
    fun refresh(nowMs: Long, vararg raw: Long) {
        if (raw.none { it >= SwitchThresholds.LOST_FAR_MS }) return
        if (lastReadAtMs?.let { nowMs - it < READ_EVERY_MS } == true) return
        lastReadAtMs = nowMs
        if (runCatching { reader() }.getOrNull() == false) notCountingAtMs = nowMs
    }

    fun counted(raw: Long, nowMs: Long): Long {
        if (raw <= 0L) return raw
        val since = notCountingAtMs ?: return raw
        return minOf(raw, (nowMs - since).coerceAtLeast(0L))
    }

    private companion object { const val READ_EVERY_MS = 1_000L }
}
