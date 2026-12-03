/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * When a pairing refresh runs (BabApps #496, design E2 §1.3, round 3 M2.4). Pure: every input is passed in, the first matching row wins, and
 * every row has a name the caller says in one typed line.
 *
 * The refresh is a last resort for a user who DECLINED "Stay paired for good" (that consent, which opens no listener, is always offered first).
 */
internal object PairingRefreshPolicy {
    const val HOUR_MS = 3_600_000L

    /** What Android uses when `adb_allowed_connection_time` is unset; assumed when the setting reads 0 for a reason we cannot prove or cannot be read. */
    const val ANDROID_DEFAULT_LIMIT_MS = 604_800_000L

    /** The refresh starts this long before the limit (and the user is told when this much is left). */
    const val NOTICE_LEAD_MS = 24 * HOUR_MS

    /** Closer than this to the end, a hop cannot finish in time and is not tried. */
    const val TOO_CLOSE_MS = 10 * 60_000L

    /** One try an hour at most. */
    const val BACKOFF_MS = HOUR_MS

    /** Two hops in a row that connected but moved nothing stop the feature on this phone (one odd hop is not proof, round 3 L2). */
    const val INEFFECTIVE_LIMIT = 2

    enum class Trigger { CALL_END, ALARM }

    enum class Verdict {
        NOT_THIS_MODE, OFFLINE_RECORDING, LIMIT_OFF, LIMIT_TOO_SHORT, KEEP_PAIRED_FIRST, ALREADY_LOST, HOP_INEFFECTIVE, NOT_DUE, TOO_CLOSE, BACKING_OFF,
        CALL, GATE, NETWORK, BLOCKED, NOT_OUR_ON, HIDDEN, RUN,
    }

    data class Inputs(
        val modeActive: Boolean,
        val trigger: Trigger,
        /** The setting `adb_allowed_connection_time`; null when it cannot be read. */
        val limitMs: Long?,
        val keepPaired: KeepPairedAnswer,
        /** KeepPaired's memory says STAY_PAIRED and our own write landed (original value stored). */
        val stayPairedWritten: Boolean,
        val pairingLost: Boolean,
        /** This pass's read of the true pairing time; null when no read was tried. */
        val read: PairingRead?,
        val ineffectiveHops: Int,
        /** Our own stamp, used only when the read is not a [PairingRead.Found]. */
        val lastKeyAuthWall: Long?,
        val nowWall: Long,
        val lastTryWall: Long,
        val callBusy: Boolean,
        /** The enable gate would refuse a Wireless-debugging write (read for the alarm trigger only). */
        val gateRefuses: Boolean,
        val wifiConnected: Boolean,
        val networkTrusted: Boolean,
        val blocked: Boolean,
        val wdOnNotOurs: Boolean,
        val wdUnknownNotOurs: Boolean,
        /**
         * Off-Wi-Fi recording is on: its own loopback connects already keep Android's clock moving (the same reason [KeepPaired] skips its question),
         * and the listener it keeps open is the user's, never ours to open or close.
         */
        val offlineRecordingOn: Boolean = false,
    )

    /** [limitAssumed]: the limit was 0 without our write, or unreadable, and the run goes on as if it were seven days. */
    data class Decision(val verdict: Verdict, val limitAssumed: Boolean)

    fun decide(i: Inputs): Decision {
        fun stop(v: Verdict, assumed: Boolean = false) = Decision(v, assumed)
        if (!i.modeActive) return stop(Verdict.NOT_THIS_MODE)
        if (i.offlineRecordingOn) return stop(Verdict.OFFLINE_RECORDING)
        val limit = i.limitMs
        if (limit == 0L && i.stayPairedWritten) return stop(Verdict.LIMIT_OFF)
        val assumed = limit == null || limit == 0L
        if (!assumed && limit!! < NOTICE_LEAD_MS) return stop(Verdict.LIMIT_TOO_SHORT)
        val effective = if (assumed) ANDROID_DEFAULT_LIMIT_MS else limit!!
        // Round 3 M2.4: the hop is only for users who declined the consent; anyone not yet asked is asked first.
        if (i.keepPaired == KeepPairedAnswer.NOT_ASKED) return stop(Verdict.KEEP_PAIRED_FIRST, assumed)
        if (i.pairingLost || i.read == PairingRead.NoEntry) return stop(Verdict.ALREADY_LOST, assumed)
        if (i.ineffectiveHops >= INEFFECTIVE_LIMIT) return stop(Verdict.HOP_INEFFECTIVE, assumed)
        val last = (i.read as? PairingRead.Found)?.lastConnectionMs ?: i.lastKeyAuthWall
        if (last != null) {
            if (i.nowWall < last + effective - NOTICE_LEAD_MS) return stop(Verdict.NOT_DUE, assumed)
            if (i.nowWall > last + effective - TOO_CLOSE_MS) return stop(Verdict.TOO_CLOSE, assumed)
        }
        if (i.nowWall - i.lastTryWall in 0 until BACKOFF_MS) return stop(Verdict.BACKING_OFF, assumed)
        if (i.callBusy) return stop(Verdict.CALL, assumed)
        if (i.trigger == Trigger.ALARM && i.gateRefuses) return stop(Verdict.GATE, assumed)
        if (!i.wifiConnected || !i.networkTrusted) return stop(Verdict.NETWORK, assumed)
        if (i.blocked) return stop(Verdict.BLOCKED, assumed)
        if (i.wdOnNotOurs) return stop(Verdict.NOT_OUR_ON, assumed)
        if (i.trigger == Trigger.ALARM && i.wdUnknownNotOurs) return stop(Verdict.HIDDEN, assumed)
        return Decision(Verdict.RUN, assumed)
    }
}
