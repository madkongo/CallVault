/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import kotlinx.coroutines.CancellationException

/**
 * The C+ close pass (BabApps #496, design E2 §1.6 option C+, round 3 M2): closes a listener the hop opened and could not close (a call came,
 * the lock was busy, the process died), at the next TRUSTED Wi-Fi join or worker pass while no call is up.
 *
 * Its own rules mirror the hop's (§1.3) for a Wireless-debugging write: trusted Wi-Fi for EVERY trigger, the enable gate, "not ours", Auto
 * Blocker, a call, and a back-off. Its connect step is named: Wireless debugging on starts adbd, which reads the still-set port property and
 * reopens `0.0.0.0` for the pass itself (about 3 s, the honest window); a loopback connect then closes it, and counts as a key-authenticated
 * connect that refreshes the clock.
 *
 * Honest residual: a call that comes before the next trusted join arms Wireless debugging, and that arm reopens the listener for the whole
 * call. The call-end release (T1) closes it after the call, with the switch already ours.
 */
internal object PairingClosePass {
    /** A failed pass waits this long before the next (shorter than the hop's hour: an open listener should not wait for the next join). */
    const val BACKOFF_MS = 5 * 60_000L

    /** Failed closes after which the quick tries end and the user is told (once). The pass then goes on slowly, see [SLOW_SPACING_MS]. */
    const val MAX_TRIES = 4

    /** After the quick tries a listener that may still be open is tried again this long after the last try, until it is closed (round 3, security R1). */
    const val SLOW_SPACING_MS = 60 * 60_000L

    /** A network change, screen-on or process start asks a stood-down pass at most this often. */
    const val SLOW_URGENT_SPACING_MS = 5 * 60_000L

    /** After a network change or the process start the gap between two tries is this short (the exposure has just changed). */
    const val URGENT_SPACING_MS = 10_000L

    /** The wait before try number [tries] + 1: at once, then 30 s, 2 min, 10 min (the pass is also asked by every keep-alive tick, a minute apart). */
    fun backoffMs(tries: Int): Long = SCHEDULE_MS[tries.coerceIn(0, SCHEDULE_MS.size - 1)]

    private val SCHEDULE_MS = longArrayOf(0L, 30_000L, 2 * 60_000L, 10 * 60_000L)

    /** The alarm that wakes a close retry while the phone sleeps. */
    const val RETRY_ALARM_MS = 5 * 60_000L

    enum class Verdict { NOT_THIS_MODE, OFFLINE_RECORDING, NOTHING_TO_CLOSE, CLEAR_MARKER, CALL, NETWORK, GATE, BLOCKED, NOT_OUR_ON, BACKING_OFF, STOOD_DOWN, ADBD_DOWN, RUN }

    data class Inputs(
        val modeActive: Boolean,
        val marker: HopMarker,
        val bootCount: Int,
        val callBusy: Boolean,
        val wifiConnected: Boolean,
        val networkTrusted: Boolean,
        /** adbd is already up (a call's Wireless debugging that is ours, or USB debugging): nothing needs switching on. */
        val adbdUp: Boolean,
        val gateRefuses: Boolean,
        val blocked: Boolean,
        val wdOnNotOurs: Boolean,
        val lastTryWall: Long,
        val nowWall: Long,
        /** Off-Wi-Fi recording is on: the open listener is the user's now, so it is never closed here and the marker is dropped. */
        val offlineRecordingOn: Boolean = false,
        /** Failed closes since the listener was opened; at [MAX_TRIES] the pass stands down. */
        val closeTries: Int = 0,
        /** A network change or loss, or the process start: the spacing is short, because the exposure has just changed. */
        val urgent: Boolean = false,
    )

    /** [needsWirelessDebugging]: the pass must switch Wireless debugging on (and put it back); only then do the gate, Auto Blocker and "not ours" apply. */
    data class Decision(val verdict: Verdict, val needsWirelessDebugging: Boolean)

    /**
     * Round 2 (coordinator): a listener that may be open is closed whatever the network. With adbd already up the close is a loopback connect and
     * a `usb:`, which write no setting and need no Wi-Fi at all, so the trusted-Wi-Fi rule applies only to a pass that must switch Wireless
     * debugging on (adbd down means nothing listens, and nothing is open to the network). The pass is bounded: [MAX_TRIES] failed closes, each after
     * a longer wait, then it stands down (told). Worst time open with adbd up: the in-hop closes (about 10 s), then tries at +30 s, +2.5 min and +12.5 min
     * (every keep-alive tick is a minute apart, and a network change or the process start may ask sooner), about 13 minutes, then the user is told.
     */
    /**
     * Round 3 (security R1): STOOD_DOWN no longer ends the tries. After [MAX_TRIES] it only means "the quick tries are spent": the next try is due
     * [SLOW_SPACING_MS] after the last (or [SLOW_URGENT_SPACING_MS] on a network change, screen-on or process start), and goes on until the listener is
     * closed. Worst time open with the phone awake: about 13 min to the notice, then one try an hour. In Doze the retry alarm is
     * `setAndAllowWhileIdle`, which the platform spaces about 9 min apart or more, so a try is late by that much at most (📐 from the documentation).
     *
     * Round 4 (M1, security N1): that was too much. A listener can only be open while adbd is up, so with adbd DOWN a stood-down pass does nothing
     * ([Verdict.ADBD_DOWN]: no Wireless-debugging switch-on, no alarm faster than the daily check). With adbd UP the try needs no switch and runs at the
     * triggers (keep-alive tick, network change, screen-on, process start) with the spacings above. The duty belongs to the marker, not the mode.
     */
    fun decide(i: Inputs): Decision {
        fun stop(v: Verdict) = Decision(v, false)
        if (i.marker.stage != HopStage.ARM_SENT) return stop(Verdict.NOTHING_TO_CLOSE)
        if (i.offlineRecordingOn) return stop(Verdict.OFFLINE_RECORDING)
        // The port setting does not survive a reboot, so a marker of another boot has nothing left to close.
        if (i.marker.bootCount != i.bootCount) return stop(Verdict.CLEAR_MARKER)
        val standDown = i.closeTries >= MAX_TRIES
        val needsWd = !i.adbdUp
        // Round 4 (M1, security N1): a listener can only be open while adbd is up. After the stand-down, with adbd down, nothing listens and nothing
        // is switched on just to look: the close waits for adbd to come up (a trigger) or for the daily check.
        if (standDown && needsWd) return stop(Verdict.ADBD_DOWN)
        if (i.callBusy) return stop(Verdict.CALL)
        val spacing = when {
            standDown -> if (i.urgent) SLOW_URGENT_SPACING_MS else SLOW_SPACING_MS
            needsWd -> maxOf(backoffMs(i.closeTries), BACKOFF_MS) // a Wireless-debugging on/off is never repeated faster than this
            i.urgent -> minOf(backoffMs(i.closeTries), URGENT_SPACING_MS)
            else -> backoffMs(i.closeTries)
        }
        if (i.nowWall - i.lastTryWall in 0 until spacing) return stop(if (standDown) Verdict.STOOD_DOWN else Verdict.BACKING_OFF)
        if (needsWd) {
            if (!i.modeActive) return stop(Verdict.NOT_THIS_MODE)
            if (!i.wifiConnected || !i.networkTrusted) return stop(Verdict.NETWORK)
            if (i.wdOnNotOurs) return stop(Verdict.NOT_OUR_ON)
            if (i.blocked) return stop(Verdict.BLOCKED)
            if (i.gateRefuses) return stop(Verdict.GATE)
        }
        return Decision(Verdict.RUN, needsWd)
    }

    suspend fun run(needsWirelessDebugging: Boolean, steps: HopSteps, clock: PairingClock): PairingHop.Outcome {
        val marker = clock.marker()
        var wdStarted = false
        try {
            if (steps.vetoed()) return PairingHop.cancelledOutcome(steps, PairingHop.Stage.BEFORE_FIRE)
            clock.setLastTryWall(steps.nowWall())
            wdStarted = needsWirelessDebugging
            if (needsWirelessDebugging && !steps.connectViaWirelessDebugging()) {
                PairingHop.countFailedClose(steps, clock)
                return PairingHop.failedOutcome(steps, PairingHop.FailCode.NO_CONNECT)
            }
            val recorderAtStart = steps.recorderState() == RecorderState.ALIVE
            val startWall = steps.nowWall()
            val connected = PairingHop.waitForListener(steps)
            val proof = if (connected) closePassProof(steps, clock, startWall) else null
            val closed = PairingHop.closeAndMark(steps, clock, marker)
            val afterUsb = if (closed == CloseResult.CLOSED) {
                steps.awaitAdbdBack()
                steps.recorderState().also { steps.say(SafeLine.of(WdLines.PR_RECORDER_C2, Arg.code(it))) }
            } else {
                null
            }
            PairingHop.repairIfLost(steps, recorderAtStart, afterUsb)
            return proof ?: PairingHop.failedOutcome(steps, PairingHop.FailCode.NO_LISTENER)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            steps.say(SafeLine.of(WdLines.PR_FAILED_THREW, Arg.cls(e)))
            return PairingHop.Outcome.Failed(PairingHop.FailCode.THREW)
        } finally {
            steps.finishGate()
            if (wdStarted) PairingHop.bestEffort(steps) { steps.releaseWirelessDebugging() }
        }
    }

    /** The loopback connect was a classic key authentication: the clock moved. Read it over that connection, before the close; an unreadable read is our stamp. */
    private fun closePassProof(steps: HopSteps, clock: PairingClock, startWall: Long): PairingHop.Outcome {
        val before = clock.lastKeyAuthWall()?.let { PairingRead.Found(it) } ?: PairingRead.Unreadable(PairingRead.Why.NO_CONNECTION)
        return PairingHop.judgeProof(before, steps.readTruth(), startWall, steps, clock)
    }
}
