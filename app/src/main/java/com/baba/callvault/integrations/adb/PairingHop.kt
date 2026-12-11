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
internal enum class ClockSource { READ, STAMPED, HOP_UNCONFIRMED }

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

    /** Closes of the open listener that failed since it was opened (a pass that was only vetoed by a call does not count); [PairingClosePass.MAX_TRIES] stands the close pass down. */
    fun closeTries(): Int = 0
    fun setCloseTries(count: Int) {}

    /** The "listener could not be closed" notice (4753) was posted for the marker standing now; once per marker, reset when a new marker is set and when the listener is closed. */
    fun listenerStuckTold(): Boolean = false
    fun setListenerStuckTold(told: Boolean) {}

    /** Hops in a row that failed to connect, fire or hear the listener (not the ones a call stopped); drives the back-off and the told stand-down. */
    fun failedHops(): Int = 0
    fun setFailedHops(count: Int) {}


    /** Skips in a row because the network could not carry the listener (not on Android's list, no Wi-Fi); stretches the alarm's wait. */
    fun netSkips(): Int = 0
    fun setNetSkips(count: Int) {}

    /** Raw store for [untrustedNetworks]: `cycle|hash,hash`, or null. */
    fun untrustedRaw(): String? = null
    fun setUntrustedRaw(raw: String?) {}

    /**
     * The networks (hashes) judged "not on Android's list" in THIS cycle: the memory belongs to the pairing time it was taken under, so a hop that moves
     * the clock, a new pairing or a new read forgets it (round 3, M1).
     */
    fun untrustedNetworks(): Set<String> {
        val raw = untrustedRaw() ?: return emptySet()
        val cycle = raw.substringBefore('|').toLongOrNull() ?: return emptySet()
        if (cycle != (lastKeyAuthWall() ?: 0L)) return emptySet()
        return raw.substringAfter('|').split(',').filter { it.isNotEmpty() }.toSet()
    }

    fun rememberUntrusted(hash: String) {
        val kept = (untrustedNetworks() + hash).toList().takeLast(MAX_UNTRUSTED_NETWORKS)
        setUntrustedRaw("${lastKeyAuthWall() ?: 0L}|${kept.joinToString(",")}")
    }

    companion object {
        const val MAX_UNTRUSTED_NETWORKS = 8
    }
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

    /** True when adbd already listens on a tcp port (the user's, another app's, or one left by an earlier hop): never replaced and never closed by the hop. */
    fun foreignTcpListener(): Boolean = false

    /** Whether this network may carry the listener, read over the connection we hold (never from location); [PairingNetworkTrust.Verdict.TRUSTED] by default for fakes. */
    fun networkTrust(): PairingNetworkTrust.Verdict = PairingNetworkTrust.Verdict.TRUSTED

    /** The probe's hash of the network we are on now (never the BSSID itself), or null when it cannot be told. */
    fun currentNetworkHash(): String? = null

    /** The close pass gave up after [PairingClosePass.MAX_TRIES] tries: the user is told once. */
    fun tellListenerStuck() {}
    fun clearListenerStuck() {}
}

/** How a hop ended, for the always-on line every hop writes at its end (the owner's audit trail of a short open window). */
internal enum class HopEnd { DONE, INEFFECTIVE, FAILED, CANCELLED, SKIPPED, ABORTED }

/**
 * The hop (BabApps #496, design E2 §1.5, round 3): one short classic key-authenticated connect, so Android's 7-day clock moves for a user
 * who declined "Stay paired for good". `tcpip:` opens a listener, a loopback connect authenticates our key, the proof is read over THAT connection
 * (round 3 M1), then `usb:` closes the listener. The recorder is checked after each adbd restart and relaunched after the close if the restart
 * took it (the measured emulator death).
 *
 * Round 2: adbd that already listens on a tcp port is never replaced or closed (H2); the alarm reads the true time after it connects and decides
 * again (H1); the close is tried again inside the hop and then left to a bounded close pass (security HIGH, M3, M4); every hop says its start and end.
 */
internal object PairingHop {
    const val LISTENER_WAIT_MS = 12_000L
    const val SLICE_MS = 1_000L

    /** One loopback connect (the budget of [AdbShell.pairingConnectLoopbackOnce]); a listener is only waited for while one more try still fits. */
    const val LOOPBACK_TRY_MS = 1_000L

    /** The wait for an adbd that already listens: it answers at once or not at all. */
    const val EXISTING_WAIT_MS = 3_000L

    /** Past this much elapsed time before the fire (a slow Wireless-debugging connect), the hop is not fired: the rest could outrun the wakelock. */
    const val HOP_BUDGET_MS = 15_000L

    /** A second in-hop close try only starts before this. */
    const val CLOSE_RETRY_UNTIL_MS = 40_000L

    /**
     * Everything after the fire, every step at its bound (📐 by code): lock 5 + fire 3, listener 12, proof read 2, closes (the second starts before 40 s
     * and takes at most 5 + 1 + 3), adbd back 3, C2 ping 0.5, relaunch 10: the last one begins by 40 + 9 + 3.5 and ends within 48 s of the budget cutoff.
     */
    const val POST_FIRE_WORST_MS = 48_000L

    /**
     * The longest a ring that lands right after the veto passed is held up by the hop: the fire's own cap 3 + one connect already in flight 1 +
     * the recorder ping 0.5 + the recorder's bring-up 5 (measured on the emulator, 4.9 s). Every later step asks the veto first.
     */
    const val WORST_CALL_DELAY_MS = 9_500L

    /** Closes tried inside the hop itself before the listener is left to the close pass. */
    const val HOP_CLOSE_TRIES = 3

    /** A found pairing time within this of the hop's start counts as new when there is no earlier reading to compare. */
    private const val SKEW_MS = 60_000L

    enum class FailCode { NO_CONNECT, BUSY, NOT_SENT, NO_LISTENER, THREW, EXISTING_LISTENER }

    enum class Stage { BEFORE_FIRE, BUDGET, LISTENER }

    enum class Via { ALARM, CALL_END }

    enum class Proof { MOVED, UNVERIFIED }

    sealed class Outcome {
        /** [moved]: true the proof moved, null it could not be read. */
        data class Done(val moved: Boolean?) : Outcome()
        object Ineffective : Outcome()
        data class Failed(val code: FailCode) : Outcome()
        data class Cancelled(val stage: Stage) : Outcome()

        /** The read taken after connecting says the hop is not needed (or cannot be judged): nothing was fired. */
        data class Skipped(val verdict: PairingRefreshPolicy.Verdict) : Outcome()
    }

    suspend fun run(
        via: Via,
        before: PairingRead,
        steps: HopSteps,
        clock: PairingClock,
        recheck: (PairingRead) -> PairingRefreshPolicy.Verdict? = { null },
    ): Outcome {
        steps.say(SafeLine.of(WdLines.PR_START, Arg.code(via)))
        val outcome = try {
            attempt(via, before, steps, clock, recheck)
        } catch (e: CancellationException) {
            steps.say(SafeLine.of(WdLines.PR_END, Arg.code(HopEnd.ABORTED)))
            throw e
        }
        steps.say(
            SafeLine.of(
                WdLines.PR_END,
                Arg.code(
                    when (outcome) {
                        is Outcome.Done -> HopEnd.DONE
                        Outcome.Ineffective -> HopEnd.INEFFECTIVE
                        is Outcome.Failed -> HopEnd.FAILED
                        is Outcome.Cancelled -> HopEnd.CANCELLED
                        is Outcome.Skipped -> HopEnd.SKIPPED
                    },
                ),
            ),
        )
        return outcome
    }

    private suspend fun attempt(
        via: Via,
        before: PairingRead,
        steps: HopSteps,
        clock: PairingClock,
        recheck: (PairingRead) -> PairingRefreshPolicy.Verdict?,
    ): Outcome {
        var armed = false
        var closeTried = false
        var recorderAtStart = false
        var wdTouched = false
        try {
            // Set first: a hop that fails anywhere (even before the fire) backs off from here, never re-tries on the hour for ever (round 2 H1b).
            clock.setLastTryWall(steps.nowWall())
            var earlier = before
            if (via == Via.ALARM) {
                wdTouched = true
                if (!steps.connectViaWirelessDebugging()) return failed(steps, FailCode.NO_CONNECT)
                // H1: the alarm's own read is taken before any connection exists, so it knows nothing. Read the truth now, keep it, and decide again.
                val fresh = steps.readTruth()
                commitRead(fresh, clock)
                recheck(fresh)?.let { verdict ->
                    steps.say(SafeLine.of(WdLines.PR_SKIP, Arg.code(verdict)))
                    return Outcome.Skipped(verdict)
                }
                earlier = fresh
            }
            // H2: adbd already listens on a tcp port: it is not ours to replace or close. Connect over it, or say why not. Asked AFTER the alarm's
            // Wireless-debugging connect: the port setting outlives adbd, so with adbd down at the alarm nothing listens yet (round 3, LOW L1).
            if (steps.foreignTcpListener()) return viaExistingListener(earlier, steps, clock)
            recorderAtStart = steps.recorderState() == RecorderState.ALIVE
            if (steps.vetoed()) return cancelled(steps, Stage.BEFORE_FIRE)
            // Round 2b: a listener on 0.0.0.0 is opened only on a network Android itself trusts for Wireless debugging (read as the shell over the
            // connection we hold). Unreadable is not trusted; the feature then falls back to the notice and the Stay paired offer.
            val net = steps.networkTrust()
            if (net != PairingNetworkTrust.Verdict.TRUSTED) {
                steps.say(SafeLine.of(WdLines.PR_NO_LISTENER_HERE, Arg.code(net)))
                // A verdict about the network itself (not a read that failed) is remembered for the cycle, so the next alarm does not look again (M1).
                if (net != PairingNetworkTrust.Verdict.UNREADABLE) steps.currentNetworkHash()?.let { clock.rememberUntrusted(it) }
                return Outcome.Skipped(PairingRefreshPolicy.Verdict.NETWORK)
            }
            if (steps.elapsedMs() > HOP_BUDGET_MS) return cancelled(steps, Stage.BUDGET)
            val startWall = steps.nowWall()
            val marker = HopMarker(HopStage.ARM_SENT, steps.bootCount())
            clock.setCloseTries(0)
            clock.setListenerStuckTold(false)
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
            val proof = if (connected) judge(earlier, steps.readTruth(), startWall, steps, clock) else null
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
            throw e // the marker stays: the close pass closes it
        } catch (e: Exception) {
            steps.say(SafeLine.of(WdLines.PR_FAILED_THREW, Arg.cls(e)))
            if (armed) {
                if (!closeTried) bestEffort(steps) { runBlockingClose(steps, clock) }
                // L1: the restart already happened, so the recorder is repaired here too (a relaunch is idempotent).
                bestEffort(steps) { repairIfLost(steps, recorderAtStart, RecorderState.UNKNOWN) }
            }
            return Outcome.Failed(FailCode.THREW)
        } finally {
            steps.finishGate()
            if (wdTouched) bestEffort(steps) { steps.releaseWirelessDebugging() }
        }
    }

    /** A close in the failure tail: one try, counted like any other, without the pauses of the retry loop. */
    private fun runBlockingClose(steps: HopSteps, clock: PairingClock) {
        val result = steps.closeUsb()
        steps.say(SafeLine.of(WdLines.PR_CLOSED, Arg.code(result)))
        applyCloseResult(steps, clock, result, clock.marker())
    }

    private suspend fun viaExistingListener(before: PairingRead, steps: HopSteps, clock: PairingClock): Outcome {
        steps.say(SafeLine.of(WdLines.PR_USED_EXISTING))
        val startWall = steps.nowWall()
        if (!awaitListener(steps, EXISTING_WAIT_MS)) return if (steps.vetoed()) cancelled(steps, Stage.LISTENER) else failed(steps, FailCode.EXISTING_LISTENER)
        return judge(before, steps.readTruth(), startWall, steps, clock)
    }

    private suspend fun awaitListener(steps: HopSteps, waitMs: Long = LISTENER_WAIT_MS): Boolean {
        val start = steps.elapsedMs()
        // A try is only started while one more still fits the wait, and never while a call signal is up (M2).
        while (steps.elapsedMs() - start + LOOPBACK_TRY_MS <= waitMs) {
            if (steps.vetoed()) return false
            if (steps.connectLoopbackOnce()) {
                steps.say(SafeLine.of(WdLines.PR_LISTENER_UP, Arg.ms(steps.elapsedMs() - start)))
                return true
            }
            steps.pause(SLICE_MS)
        }
        steps.say(SafeLine.of(WdLines.PR_LISTENER_NONE, Arg.ms(waitMs)))
        return false
    }

    /** What a read says is kept as the clock whenever it is a time (the read wins over a stamp or an older read, a re-pair included). */
    internal fun commitRead(read: PairingRead, clock: PairingClock) {
        if (read is PairingRead.Found) clock.setLastKeyAuth(read.lastConnectionMs, ClockSource.READ)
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
                commitRead(after, clock)
                clock.setIneffectiveHops(0)
                steps.say(SafeLine.of(WdLines.PR_DONE, Arg.code(Proof.MOVED)))
                Outcome.Done(moved = true)
            }
            false -> {
                commitRead(after, clock)
                val count = clock.ineffectiveHops() + 1
                clock.setIneffectiveHops(count)
                steps.say(SafeLine.of(WdLines.PR_INEFFECTIVE, Arg.count(count), Arg.count(PairingRefreshPolicy.INEFFECTIVE_LIMIT)))
                Outcome.Ineffective
            }
            null -> {
                // The proof cannot be read (Android 12+ prints the keystore as text it already destroyed): our own clock starts here, as its own source
                // so a later expiry can be counted against the hop (PairingClockReset.onPaired).
                clock.setLastKeyAuth(steps.nowWall(), ClockSource.HOP_UNCONFIRMED)
                steps.say(SafeLine.of(WdLines.PR_DONE, Arg.code(Proof.UNVERIFIED)))
                Outcome.Done(moved = null)
            }
        }
    }

    /**
     * The close, tried again inside the hop while it only FAILED (never while a call is up), and what it leaves in the marker: a listener that is
     * gone (or was never ours) clears it and the count; a busy or failed close keeps it for the close pass, which stands down after
     * [PairingClosePass.MAX_TRIES] failed passes and tells the user.
     */
    internal suspend fun closeAndMark(steps: HopSteps, clock: PairingClock, marker: HopMarker): CloseResult {
        var result = steps.closeUsb()
        var tries = 1
        while (result == CloseResult.FAILED && tries < HOP_CLOSE_TRIES && !steps.vetoed() && steps.elapsedMs() < CLOSE_RETRY_UNTIL_MS) {
            steps.say(SafeLine.of(WdLines.PR_CLOSE_RETRY, Arg.count(tries)))
            steps.pause(SLICE_MS)
            result = steps.closeUsb()
            tries++
        }
        steps.say(SafeLine.of(WdLines.PR_CLOSED, Arg.code(result)))
        applyCloseResult(steps, clock, result, marker)
        return result
    }

    private fun applyCloseResult(steps: HopSteps, clock: PairingClock, result: CloseResult, marker: HopMarker) {
        when (result) {
            CloseResult.CLOSED, CloseResult.NOT_OURS, CloseResult.NO_LISTENER -> {
                clock.setMarker(HopMarker(HopStage.NONE, marker.bootCount))
                clearStuckIfTold(steps, clock)
                clock.setCloseTries(0)
            }
            CloseResult.BUSY, CloseResult.FAILED -> {
                steps.say(SafeLine.of(WdLines.PR_RESUME_WAIT, Arg.code(result)))
                // A call in the way is the call's, not a failed close: the listener is closed after it.
                // Round 5 (security N3): the user is told at the first failed close of the marker (one notice per marker), not only at the stand-down.
                if (!(result == CloseResult.BUSY && steps.vetoed())) {
                    countFailedClose(steps, clock)
                    tellStuckOnce(steps, clock)
                }
            }
        }
    }

    /** One failed close pass; from the last allowed one on, the pass has stood down: the user is told once per marker (round 4: not only at an exact count). */
    internal fun countFailedClose(steps: HopSteps, clock: PairingClock) {
        val count = clock.closeTries() + 1
        clock.setCloseTries(count)
        if (count >= PairingClosePass.MAX_TRIES) tellStuckOnce(steps, clock, count)
    }

    /** Tells the user (4753) once for the marker standing now; the flag is reset by a new marker and by a close. */
    internal fun tellStuckOnce(steps: HopSteps, clock: PairingClock, count: Int = clock.closeTries()) {
        if (clock.listenerStuckTold()) return
        steps.say(SafeLine.of(WdLines.PR_CLOSE_STOOD_DOWN, Arg.count(count)))
        steps.tellListenerStuck()
        clock.setListenerStuckTold(true)
    }

    /** The marker ended (closed, rebooted, the user's now): a notice that was posted for it goes. */
    internal fun clearStuckIfTold(steps: HopSteps, clock: PairingClock) {
        if (!clock.listenerStuckTold() && clock.closeTries() < PairingClosePass.MAX_TRIES) return
        steps.clearListenerStuck()
        clock.setListenerStuckTold(false)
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
