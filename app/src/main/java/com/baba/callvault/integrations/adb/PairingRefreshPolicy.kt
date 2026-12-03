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

    /** One try an hour at most (a hop that keeps failing waits longer: see [backoffMs]). */
    const val BACKOFF_MS = HOUR_MS

    /** Two hops in a row that connected but moved nothing stop the feature on this phone (one odd hop is not proof, round 3 L2). */
    const val INEFFECTIVE_LIMIT = 2

    /** Alarm runs in a row without a clock and without a readable pairing time, after which the alarm stops. */
    const val UNKNOWN_READS_LIMIT = 3

    /** After this many failed hops in a row the user is told once (in the last day, on proof). */
    const val FAILED_NOTICE_AFTER = 3

    /** The wait after a hop that was tried, [failedHops] of them failed in a row: an hour, then longer, never more than [MAX_BACKOFF_MS]. */
    fun backoffMs(failedHops: Int): Long = minOf(BACKOFF_MS shl failedHops.coerceIn(0, 3), MAX_BACKOFF_MS)

    const val MAX_BACKOFF_MS = 8 * HOUR_MS

    enum class Trigger { CALL_END, ALARM }

    enum class Verdict {
        NOT_THIS_MODE, OFFLINE_RECORDING, LIMIT_OFF, LIMIT_TOO_SHORT, KEEP_PAIRED_FIRST, ALREADY_LOST, HOP_INEFFECTIVE, NOT_DUE, TOO_CLOSE, BACKING_OFF,
        CALL, GATE, NETWORK, BLOCKED, NOT_OUR_ON, HIDDEN, UNKNOWN_CLOCK, RUN,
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
        /** Hops in a row that failed; stretches the back-off (see [backoffMs]). */
        val failedHops: Int = 0,
        /** Alarm runs in a row that had no clock and could not read one. */
        val unknownReads: Int = 0,
    )

    /** [limitAssumed]: the limit was 0 without our write, or unreadable, and the run goes on as if it were seven days. */
    data class Decision(val verdict: Verdict, val limitAssumed: Boolean)

    private fun effectiveLimit(i: Inputs): Long {
        val limit = i.limitMs
        return if (limit == null || limit == 0L) ANDROID_DEFAULT_LIMIT_MS else limit
    }

    /**
     * What the pairing time itself says, from a read taken over a connection that exists (the alarm's, after it connected): null when the hop may
     * go on. A read that is not a time falls back to our own clock; with neither there is nothing to judge by, so no hop (round 2 H1).
     */
    fun clockVerdict(i: Inputs): Verdict? {
        if (i.pairingLost || i.read == PairingRead.NoEntry) return Verdict.ALREADY_LOST
        val last = (i.read as? PairingRead.Found)?.lastConnectionMs ?: i.lastKeyAuthWall ?: return Verdict.UNKNOWN_CLOCK
        val effective = effectiveLimit(i)
        if (i.nowWall < last + effective - NOTICE_LEAD_MS) return Verdict.NOT_DUE
        if (i.nowWall > last + effective - TOO_CLOSE_MS) return Verdict.TOO_CLOSE
        return null
    }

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
        // An alarm that has not connected yet has no true time to judge by (its stored clock may be a re-pair's stale one): the clock is judged after
        // it connects and reads (round 2 H1). Everything else judges now.
        val clockAfterConnect = i.trigger == Trigger.ALARM && i.read != null && i.read !is PairingRead.Found
        if (last == null && i.unknownReads >= UNKNOWN_READS_LIMIT) return stop(Verdict.UNKNOWN_CLOCK, assumed)
        if (!clockAfterConnect) {
            if (last == null) {
                // A call's read that could not read, with no clock: nothing says the pairing is due, so no hop (the alarm reads it).
                if (i.trigger == Trigger.CALL_END) return stop(Verdict.UNKNOWN_CLOCK, assumed)
            } else {
                if (i.nowWall < last + effective - NOTICE_LEAD_MS) return stop(Verdict.NOT_DUE, assumed)
                if (i.nowWall > last + effective - TOO_CLOSE_MS) return stop(Verdict.TOO_CLOSE, assumed)
            }
        }
        if (i.nowWall - i.lastTryWall in 0 until backoffMs(i.failedHops)) return stop(Verdict.BACKING_OFF, assumed)
        if (i.callBusy) return stop(Verdict.CALL, assumed)
        if (i.trigger == Trigger.ALARM && i.gateRefuses) return stop(Verdict.GATE, assumed)
        if (!i.wifiConnected || !i.networkTrusted) return stop(Verdict.NETWORK, assumed)
        if (i.blocked) return stop(Verdict.BLOCKED, assumed)
        if (i.wdOnNotOurs) return stop(Verdict.NOT_OUR_ON, assumed)
        if (i.trigger == Trigger.ALARM && i.wdUnknownNotOurs) return stop(Verdict.HIDDEN, assumed)
        return Decision(Verdict.RUN, assumed)
    }
}
