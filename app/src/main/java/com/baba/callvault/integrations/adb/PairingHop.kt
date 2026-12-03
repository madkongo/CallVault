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

/** When our key last made a key-authenticated connection, and where we got the number. */
internal enum class ClockSource { READ, STAMPED }

/** The one marker of the hop: `tcpip:` was sent and the listener is not known to be closed, for the boot it belongs to (the setting does not survive a reboot). */
internal enum class HopStage { NONE, ARM_SENT }

internal data class HopMarker(val stage: HopStage, val bootCount: Int)

/** Storage seam for the pairing clock ([PairingClockStore] is the phone's). */
internal interface PairingClock {
    fun lastKeyAuthWall(): Long?
    fun setLastKeyAuth(wall: Long, source: ClockSource)
    fun source(): ClockSource?
    fun marker(): HopMarker
    fun setMarker(marker: HopMarker)
    fun lastTryWall(): Long
    fun setLastTryWall(wall: Long)
    fun ineffectiveHops(): Int
    fun setIneffectiveHops(count: Int)

    /** The wall time of the wake-up alarm now pending, 0 when none (so a pass does not keep pushing it out). */
    fun plannedAt(): Long = 0L
    fun setPlannedAt(wall: Long) {}

    /** The pairing time (`last`) the "can't refresh" notice was last posted for; 0 when never. One notice per cycle. */
    fun noticeFor(): Long = 0L
    fun setNoticeFor(last: Long) {}

    /** The notice (or the dialog) asked the Home question again: "Stay paired for good?" is offered once more to a user who kept the limit. */
    fun offerPending(): Boolean = false
    fun setOfferPending(pending: Boolean) {}
}

internal enum class RelaunchFail { TIMEOUT, REFUSED }

/** What the recorder's binder said after an adbd restart; an unreadable answer is treated as lost (a relaunch is idempotent). */
internal enum class RecorderState { ALIVE, LOST, UNKNOWN }

internal enum class FireResult { FIRED, BUSY, NOT_SENT }

internal enum class CloseResult { CLOSED, BUSY, NOT_OURS, NO_LISTENER, FAILED }

internal sealed class Relaunch {
    data class Back(val ms: Long) : Relaunch()
    data class NotBack(val code: RelaunchFail) : Relaunch()
    object HandedToCall : Relaunch()
}

/**
 * Everything the hop reads or does on the phone (the pattern of [WorkSteps]): a test brings fakes and proves the order, the stops and the
 * clean-up without a phone. Every method answers a closed result and never throws what the phone said.
 */
internal interface HopSteps {
    /** The composed call veto V (memory reads only): a call is up, the probe gate was cancelled, or a call signal came since the run began. */
    fun vetoed(): Boolean
    fun elapsedMs(): Long
    fun nowWall(): Long
    fun bootCount(): Int
    suspend fun pause(ms: Long)

    /** Alarm trigger step 1: Wireless debugging on through the enable gate, and a connection over it. False when either failed. */
    fun connectViaWirelessDebugging(): Boolean

    /** `tcpip:` on the existing connection, under the heavy lock with a stop (never the full arm). */
    fun fireTcpip(): FireResult

    /** One bounded try to connect over loopback (a classic key-authenticated connect). */
    fun connectLoopbackOnce(): Boolean
    fun recorderState(): RecorderState

    /** Reads our own pairing time over the connection now open (never logs the output). */
    fun readTruth(): PairingRead

    /** `usb:` on the existing connection, under the heavy lock with a stop, only when the listening port is ours. */
    fun closeUsb(): CloseResult

    /** Waits (bounded) until adbd is seen running again after a restart. */
    fun awaitAdbdBack(): Boolean

    /** Ends the hop's own hold on the probe gate (idempotent), so the recorder's relaunch is not cancelled by it. */
    fun finishGate()
    fun relaunchRecorder(): Relaunch
    fun askRecovery()
    fun releaseWirelessDebugging()
    fun say(line: SafeLine)
}

/**
 * The hop (BabApps #496, design E2 §1.5, round 3): one short classic key-authenticated connect, so Android's 7-day clock moves for a user
 * who declined "Stay paired for good". `tcpip:` opens a listener, a loopback connect authenticates our key, the proof is read over THAT connection
 * (round 3 M1), then `usb:` closes the listener. The recorder is checked after each adbd restart and relaunched after the close if the restart
 * took it (the measured emulator death).
 */
internal object PairingHop {
    const val LISTENER_WAIT_MS = 12_000L
    const val SLICE_MS = 1_000L
    const val HOP_BUDGET_MS = 47_000L

    /** A found pairing time within this of the hop's start counts as new when there is no earlier reading to compare. */
    private const val SKEW_MS = 60_000L

    enum class FailCode { NO_CONNECT, BUSY, NOT_SENT, NO_LISTENER, THREW }

    enum class Stage { BEFORE_FIRE, BUDGET, LISTENER }

    enum class Via { ALARM, CALL_END }

    enum class Proof { MOVED, UNVERIFIED }

    sealed class Outcome {
        /** [moved]: true the proof moved, null it could not be read. */
        data class Done(val moved: Boolean?) : Outcome()
        object Ineffective : Outcome()
        data class Failed(val code: FailCode) : Outcome()
        data class Cancelled(val stage: Stage) : Outcome()
    }

    suspend fun run(via: Via, before: PairingRead, steps: HopSteps, clock: PairingClock): Outcome {
        var armed = false
        var closeTried = false
        try {
            steps.say(SafeLine.of(WdLines.PR_START, Arg.code(via)))
            if (via == Via.ALARM && !steps.connectViaWirelessDebugging()) return failed(steps, FailCode.NO_CONNECT)
            val recorderAtStart = steps.recorderState() == RecorderState.ALIVE
            if (steps.vetoed()) return cancelled(steps, Stage.BEFORE_FIRE)
            if (steps.elapsedMs() > HOP_BUDGET_MS) return cancelled(steps, Stage.BUDGET)
            val startWall = steps.nowWall()
            clock.setLastTryWall(startWall)
            val marker = HopMarker(HopStage.ARM_SENT, steps.bootCount())
            clock.setMarker(marker)
            armed = true
            when (steps.fireTcpip()) {
                FireResult.BUSY -> return notFired(steps, clock, marker, FailCode.BUSY)
                FireResult.NOT_SENT -> return notFired(steps, clock, marker, FailCode.NOT_SENT)
                FireResult.FIRED -> Unit
            }
            val connected = awaitListener(steps)
            val afterTcpip = steps.recorderState()
            steps.say(SafeLine.of(WdLines.PR_RECORDER_C1, Arg.code(afterTcpip)))
            // Round 3 M1: the proof is read over the connection that just authenticated, BEFORE the close ends it.
            val proof = if (connected) judge(before, steps.readTruth(), startWall, steps, clock) else null
            closeTried = true
            val closed = closeAndMark(steps, clock, marker)
            val afterUsb = if (closed == CloseResult.CLOSED) {
                steps.awaitAdbdBack()
                steps.recorderState().also { steps.say(SafeLine.of(WdLines.PR_RECORDER_C2, Arg.code(it))) }
            } else {
                null
            }
            repairIfLost(steps, recorderAtStart, afterTcpip, afterUsb)
            return proof ?: if (steps.vetoed() && !connected) cancelled(steps, Stage.LISTENER) else failed(steps, FailCode.NO_LISTENER)
        } catch (e: CancellationException) {
            throw e // the marker stays: the close-only resume (or the close pass) closes it
        } catch (e: Exception) {
            if (armed && !closeTried) bestEffort(steps) { steps.closeUsb() }
            steps.say(SafeLine.of(WdLines.PR_FAILED_THREW, Arg.cls(e)))
            return Outcome.Failed(FailCode.THREW)
        } finally {
            steps.finishGate()
            if (via == Via.ALARM) bestEffort(steps) { steps.releaseWirelessDebugging() }
        }
    }

    private suspend fun awaitListener(steps: HopSteps): Boolean {
        val start = steps.elapsedMs()
        do {
            if (steps.vetoed()) return false
            if (steps.connectLoopbackOnce()) {
                steps.say(SafeLine.of(WdLines.PR_LISTENER_UP, Arg.ms(steps.elapsedMs() - start)))
                return true
            }
            steps.pause(SLICE_MS)
        } while (steps.elapsedMs() - start < LISTENER_WAIT_MS)
        steps.say(SafeLine.of(WdLines.PR_LISTENER_NONE, Arg.ms(LISTENER_WAIT_MS)))
        return false
    }

    /** Compares the proof with the earlier reading and commits what is true: a moved value is the clock, an unmoved one is counted, an unreadable one is our stamp. */
    private fun judge(before: PairingRead, after: PairingRead, startWall: Long, steps: HopSteps, clock: PairingClock): Outcome {
        val moved: Boolean? = when {
            after !is PairingRead.Found -> null
            before is PairingRead.Found -> after.lastConnectionMs > before.lastConnectionMs
            else -> after.lastConnectionMs >= startWall - SKEW_MS
        }
        return when (moved) {
            true -> {
                clock.setLastKeyAuth((after as PairingRead.Found).lastConnectionMs, ClockSource.READ)
                clock.setIneffectiveHops(0)
                steps.say(SafeLine.of(WdLines.PR_DONE, Arg.code(Proof.MOVED)))
                Outcome.Done(moved = true)
            }
            false -> {
                val count = clock.ineffectiveHops() + 1
                clock.setIneffectiveHops(count)
                steps.say(SafeLine.of(WdLines.PR_INEFFECTIVE, Arg.count(count), Arg.count(PairingRefreshPolicy.INEFFECTIVE_LIMIT)))
                Outcome.Ineffective
            }
            null -> {
                clock.setLastKeyAuth(steps.nowWall(), ClockSource.STAMPED)
                steps.say(SafeLine.of(WdLines.PR_DONE, Arg.code(Proof.UNVERIFIED)))
                Outcome.Done(moved = null)
            }
        }
    }

    /** The close, and what it leaves in the marker: a listener that is gone (or was never ours) clears it, a busy or failed close keeps it for the resume. */
    internal fun closeAndMark(steps: HopSteps, clock: PairingClock, marker: HopMarker): CloseResult {
        val result = steps.closeUsb()
        steps.say(SafeLine.of(WdLines.PR_CLOSED, Arg.code(result)))
        when (result) {
            CloseResult.CLOSED, CloseResult.NOT_OURS, CloseResult.NO_LISTENER -> clock.setMarker(HopMarker(HopStage.NONE, marker.bootCount))
            CloseResult.BUSY, CloseResult.FAILED -> steps.say(SafeLine.of(WdLines.PR_RESUME_WAIT, Arg.code(result)))
        }
        return result
    }

    /**
     * Step 6: a recorder that was up before and is lost or unknown after an adbd restart is relaunched here, after the hop's own gate is
     * finished (else the relaunch would cancel the hop), unless a call is up (its ring's bring-up relaunches it). A failed relaunch asks the
     * keep-alive's own recovery.
     */
    internal fun repairIfLost(steps: HopSteps, recorderAtStart: Boolean, vararg checks: RecorderState?) {
        if (!recorderAtStart) return
        if (checks.none { it != null && it != RecorderState.ALIVE }) return
        steps.finishGate()
        if (steps.vetoed()) {
            steps.say(SafeLine.of(WdLines.PR_RECORDER_HANDED))
            return
        }
        when (val r = steps.relaunchRecorder()) {
            is Relaunch.Back -> steps.say(SafeLine.of(WdLines.PR_RECORDER_BACK, Arg.ms(r.ms)))
            is Relaunch.NotBack -> {
                steps.say(SafeLine.of(WdLines.PR_RECORDER_NOT_BACK, Arg.code(r.code)))
                steps.askRecovery()
            }
            Relaunch.HandedToCall -> steps.say(SafeLine.of(WdLines.PR_RECORDER_HANDED))
        }
    }

    /** A clean-up step that must not stop the others: a failure is said by class and never thrown (a cancellation is: it is not ours to swallow). */
    internal fun bestEffort(steps: HopSteps, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            steps.say(SafeLine.of(WdLines.PR_FAILED_THREW, Arg.cls(e)))
        }
    }

    private fun notFired(steps: HopSteps, clock: PairingClock, marker: HopMarker, code: FailCode): Outcome {
        clock.setMarker(HopMarker(HopStage.NONE, marker.bootCount))
        return failed(steps, code)
    }

    private fun failed(steps: HopSteps, code: FailCode): Outcome {
        steps.say(SafeLine.of(WdLines.PR_FAILED, Arg.code(code)))
        return Outcome.Failed(code)
    }

    private fun cancelled(steps: HopSteps, stage: Stage): Outcome {
        steps.say(SafeLine.of(WdLines.PR_CANCELLED, Arg.code(stage)))
        return Outcome.Cancelled(stage)
    }

    internal fun failedOutcome(steps: HopSteps, code: FailCode) = failed(steps, code)
    internal fun cancelledOutcome(steps: HopSteps, stage: Stage) = cancelled(steps, stage)
    internal suspend fun waitForListener(steps: HopSteps): Boolean = awaitListener(steps)
    internal fun judgeProof(before: PairingRead, after: PairingRead, startWall: Long, steps: HopSteps, clock: PairingClock) = judge(before, after, startWall, steps, clock)
}
