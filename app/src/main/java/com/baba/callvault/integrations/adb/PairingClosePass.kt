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

    enum class Verdict { NOT_THIS_MODE, OFFLINE_RECORDING, NOTHING_TO_CLOSE, CLEAR_MARKER, CALL, NETWORK, GATE, BLOCKED, NOT_OUR_ON, BACKING_OFF, RUN }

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
    )

    /** [needsWirelessDebugging]: the pass must switch Wireless debugging on (and put it back); only then do the gate, Auto Blocker and "not ours" apply. */
    data class Decision(val verdict: Verdict, val needsWirelessDebugging: Boolean)

    fun decide(i: Inputs): Decision {
        fun stop(v: Verdict) = Decision(v, false)
        if (!i.modeActive) return stop(Verdict.NOT_THIS_MODE)
        if (i.marker.stage != HopStage.ARM_SENT) return stop(Verdict.NOTHING_TO_CLOSE)
        if (i.offlineRecordingOn) return stop(Verdict.OFFLINE_RECORDING)
        // The port setting does not survive a reboot, so a marker of another boot has nothing left to close.
        if (i.marker.bootCount != i.bootCount) return stop(Verdict.CLEAR_MARKER)
        if (i.callBusy) return stop(Verdict.CALL)
        if (!i.wifiConnected || !i.networkTrusted) return stop(Verdict.NETWORK)
        if (i.nowWall - i.lastTryWall in 0 until BACKOFF_MS) return stop(Verdict.BACKING_OFF)
        val needsWd = !i.adbdUp
        if (needsWd) {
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
            if (needsWirelessDebugging && !steps.connectViaWirelessDebugging()) return PairingHop.failedOutcome(steps, PairingHop.FailCode.NO_CONNECT)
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
