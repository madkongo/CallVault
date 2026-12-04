/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The phone-call service's two call-start counters (W3-G06 §2.2, N2-017).
 *
 * - [stopCount] counts every STOP. It only goes up: a later START cannot reset it, which is what the old `stopRequested` flag
 *   allowed (every accepted START cleared it, so a STOP that arrived during a slow start could be forgotten by the next call's START).
 * - [startSerial] counts every accepted START. A start whose serial is no longer the current one belongs to an earlier call: its
 *   shared writes (the notice, the service state, stopping the service) are skipped, so they cannot touch the newer start (R3-M1).
 *
 * Written only on the service's main thread (its command handler), read from the start's IO thread: `@Volatile` (checklist 9).
 */
class CallStartSerials(private val userStopped: () -> Boolean = { false }) {

    @Volatile
    var stopCount: Long = 0L
        private set

    @Volatile
    var startSerial: Long = 0L
        private set

    /** A STOP for any call (the call ended, an explicit stop, the service going away). */
    fun onStop() {
        stopCount++
    }

    /** An accepted START: a new serial, and the budget the start runs under. */
    fun onAcceptedStart(nowMs: Long): CallStartBudget {
        startSerial++
        return CallStartBudget(startSerial, stopCount, nowMs, this)
    }

    /** The serial a STANDBY for a new call made current while a start waited (general M3); 0 when none. */
    @Volatile
    var announcedSerial: Long = 0L
        private set

    /**
     * General M3 (G06-B2 r2): a STANDBY for a new call arrived while a start waited for the recorder. It ends that start (a new
     * serial), so the old start's shared clean-up is skipped and the new call's standby, applied by the caller, stays.
     */
    fun onNewCallAnnounced() {
        startSerial++
        announcedSerial = startSerial
    }

    /** Whether [serial] is still the live start: its shared writes may go ahead. */
    fun isCurrent(serial: Long): Boolean = startSerial == serial

    internal fun userStoppedNow(): Boolean = runCatching { userStopped() }.getOrDefault(false)
}

/**
 * One call start's cancel (W3-G06 §2.2): [ended] is true once a STOP arrived after this start began, a newer START was accepted, or
 * the user switched recording off (STOPPED). It reads no call state (NH2a): neither the audio mode nor READ_PHONE_STATE can cancel a
 * start. There is no total time cut; each step keeps its own bound.
 *
 * @param startedAtMs elapsedRealtime when this budget (or its renewal) began, for the log and the retry spacing.
 */
class CallStartBudget internal constructor(
    val serial: Long,
    val stopCountAtStart: Long,
    val startedAtMs: Long,
    private val serials: CallStartSerials,
) {

    /** Why [ended] is true, for the always-on line; null while the start is live. One read of the serials: see [endSnapshot]. */
    fun endReason(): String? = endSnapshot()?.reason

    /** The end reason and its code from ONE read of the serials, so the two always agree even if a STOP lands between two reads. */
    fun endSnapshot(): End? = endReasonCode()?.let { End(it.words, it) }

    /** What ended a start: the words for the String log and the closed code for the typed line. */
    data class End(val reason: String, val code: EndReasonCode)

    /** [endReason] as a closed code (BabApps #484, R1), for a typed always-on line; the String form stays for its owning batch. */
    fun endReasonCode(): EndReasonCode? = when {
        serials.stopCount != stopCountAtStart -> EndReasonCode.STOP
        serials.startSerial != serial -> if (serials.announcedSerial > serial) EndReasonCode.NEW_CALL else EndReasonCode.NEWER_START
        serials.userStoppedNow() -> EndReasonCode.SWITCHED_OFF
        else -> null
    }

    enum class EndReasonCode(val words: String) {
        STOP("a STOP arrived"), NEW_CALL("a new call was announced"), NEWER_START("a newer START was accepted"), SWITCHED_OFF("recording was switched off")
    }

    fun ended(): Boolean = endReasonCode() != null

    /**
     * R2-L1 / R3-L1: a STANDBY announcing the next call came after this start began, so its not-recorded notice is due whatever
     * else came (a STOP after or before the STANDBY included): the notice is a separate notification and cannot touch the next call's.
     */
    fun endedByNewCall(): Boolean = serials.announcedSerial > serial

    /** The same call start, timed from [nowMs] (M1): the serial and the STOP baseline are kept, so a renewal never revives it. */
    fun renewed(nowMs: Long): CallStartBudget = CallStartBudget(serial, stopCountAtStart, nowMs, serials)
}
