/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.server

import com.baba.callvault.integrations.adb.SwitchLog
import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.services.recording.CallActivity
import com.baba.callvault.services.recording.DaemonKeepAliveService
import com.baba.callvault.services.recording.ReadinessNoticeText
import com.baba.callvault.services.recording.VoipCaptureController
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SwitchLines
import com.baba.callvault.integrations.adb.BoundedName

/**
 * One switch, from the gate to the answer (W3-G05 §2, §14.1, §14.2, §15.2, §15.4). Runs on the runner's job, holding the switch lock;
 * every exit (done, abort, restore, throw) resets the phase and the lease in [ModeSwitchRunner.underSwitchLock]'s `finally`.
 */
internal class SwitchTransaction(
    private val app: Context,
    private val id: Long,
    private val target: PrivilegedMode,
    private val rollbackAllowed: Boolean,
    private val pairingAnswered: Boolean,
    private val trigger: String,
) {
    fun runLocked() {
        val end: SwitchState = try {
            ModeSwitchRunner.underSwitchLock { run() }
        } catch (t: Throwable) {
            // A throw can come after the keep-alive stop: bring it back, then say the recorder did not start (§9 A item 11).
            SwitchLog.line(app, SafeLine.of(SwitchLines.SW_TX_ENDED_BY, Arg.seq(id.toInt()), Arg.cls(t)))
            runCatching { DaemonKeepAliveService.start(app, fromSwitch = true) }
            SwitchState.Finished(id, target, SwitchOutcome(ModeSwitchResult.RecorderDidNotStart))
        }
        // Sweep M1: a keep-alive start skipped during the switch is made up once, whatever the exit, before the state is published (so
        // no next switch starts between). Never throws.
        ModeSwitchRunner.payOwedKeepAliveStart(app, id)
        ModeSwitchRunner.publish(end)
    }

    private fun finished(result: ModeSwitchResult, cause: SwitchCause? = null, listener: Boolean = false) =
        SwitchState.Finished(id, target, SwitchOutcome(result, cause, listener))

    private fun run(): SwitchState {
        val from = AppPreferences(app).getPrivilegedMode()
        if (from == target) return finishedFrom(RecorderBackend.completeSwitch(app, target, id, trigger), from, sourceServing = false)

        val host = RecorderConnection.service
        // "Source was serving" = a binder held AND alive, both positive (Q12); anything else is false.
        val sourceServing = host != null && runCatching { host.asBinder().isBinderAlive }.getOrDefault(false)
        val gate = ModeSwitchGate.check(app, host)
        if (!gate.passes) {
            SwitchLog.line(app, SafeLine.of(SwitchLines.SW_TX_REFUSED, Arg.code(from), Arg.code(target), Arg.seq(id.toInt()), Arg.code(gate)))
            return finished(if (gate == GateResult.REFUSED_CALL) ModeSwitchResult.RefusedCall else ModeSwitchResult.RefusedUnknown)
        }
        ModeSwitchRunner.enterPhase(app, id, SwitchPhase.GATE, target, ModeSwitchRunner.GATE_BOUND_MS)
        preflight()?.let { return it }
        return finishedFrom(RecorderBackend.completeSwitch(app, target, id, trigger), from, sourceServing)
    }

    /** §2.3: before anything is torn down. Null = proceed. */
    private fun preflight(): SwitchState? {
        if (!target.needsShizuku) {
            if (pairingAnswered || runCatching { AppPreferences(app).isAdbPaired() }.getOrDefault(false)) return null
            SwitchLog.line(app, SafeLine.of(SwitchLines.SW_TX_NOT_PAIRED, Arg.seq(id.toInt())))
            return SwitchState.AskingNotPaired(id, target)
        }
        val status = runCatching { RecorderBackend.shizukuStatus(app) }.getOrNull()
            ?: return finished(ModeSwitchResult.RefusedUnknown).also { SwitchLog.line(app, SafeLine.of(SwitchLines.SW_TX_SHIZUKU_UNREADABLE, Arg.seq(id.toInt()))) }
        val result = when (status) {
            ShizukuStatus.READY -> return null
            ShizukuStatus.NOT_INSTALLED -> ModeSwitchResult.ShizukuNotInstalled
            ShizukuStatus.NOT_RUNNING -> ModeSwitchResult.ShizukuNotRunning
            // Unknown, not "stopped" (BabApps #505): refused as unreadable, nothing started, stopped or killed; the line below names the status.
            ShizukuStatus.NOT_ANSWERING -> ModeSwitchResult.RefusedUnknown
            ShizukuStatus.NO_PERMISSION -> ModeSwitchResult.ShizukuNotPermitted.also { ShizukuBackend.requestPermission() }
        }
        SwitchLog.line(app, SafeLine.of(SwitchLines.SW_TX_SHIZUKU_STATUS, Arg.seq(id.toInt()), Arg.code(status)))
        return finished(result)
    }

    private fun finishedFrom(run: SwitchRun, from: PrivilegedMode, sourceServing: Boolean): SwitchState {
        val teardown = run.teardown
        if (teardown is Teardown.Aborted) {
            SwitchLog.line(app, SafeLine.of(SwitchLines.SW_TX_ABORTED, Arg.code(from), Arg.code(target), Arg.seq(id.toInt()), Arg.line(teardown.reason)))
            return finished(teardown.result)
        }
        val listener = (teardown as Teardown.Done).listenerLeftOpen
        val up = run.connected && !run.voipTimedOut
        SwitchLog.line(
            app,
            SafeLine.of(
                SwitchLines.SW_TX_RESULT, Arg.code(from), Arg.code(target), Arg.seq(id.toInt()),
                SwitchWords.word(if (up) SwitchLines.SW_UP else SwitchLines.SW_NOT_UP), Arg.flag(sourceServing), SwitchWords.causeOrNone(run.cause),
            ),
        )
        if (up) return finished(ModeSwitchResult.of(target, true, run.voipArmed, ShizukuStatus.READY), listener = listener)
        if (from != target && sourceServing && rollbackAllowed) return restore(from, run.cause ?: noAnswer())
        // Nothing to restore, or the user insisted: the target is kept and the cause is shown (§2.4, §14.2).
        if (run.connected) return finished(ModeSwitchResult.VoipNotArmed, listener = listener)
        if (target.needsShizuku && rollbackAllowed) {
            return finished(ModeSwitchResult.of(target, false, false, RecorderBackend.shizukuStatus(app)), run.cause, listener)
        }
        return finished(ModeSwitchResult.TargetDown, run.cause ?: noAnswer(), listener)
    }

    /**
     * §14.2 restore (as narrowed by §15.4 R2-M4): no call gate (a call is the reason to restore), a target check only, the target
     * stopped under the Shizuku lock, the source written back and brought up, then the question. One restore per id, never retried.
     */
    private fun restore(source: PrivilegedMode, cause: SwitchCause): SwitchState {
        ModeSwitchRunner.enterPhase(app, id, SwitchPhase.RESTORE_TEARDOWN, source, ModeSwitchRunner.TEARDOWN_BOUND_MS)
        val kept = RecorderBackend.tearDownTargetForRestore(app, target)
        if (kept != null) {
            runCatching { DaemonKeepAliveService.start(app, fromSwitch = true) }
            SwitchLog.line(app, SafeLine.of(SwitchLines.SW_TX_LATE_KEPT, Arg.seq(id.toInt()), Arg.code(target), Arg.code(kept)))
            return finished(kept)
        }
        RecorderBackend.writeModeForRestore(app, target, source, id)
        ModeSwitchRunner.enterPhase(app, id, SwitchPhase.RESTORE_BRING_UP, source, SwitchBringUp.boundFor(source))
        val sourceUp = SwitchBringUp.bringUp(app, source, endEarlyOnCall = false).connected
        runCatching { DaemonKeepAliveService.start(app, fromSwitch = true) }
        runCatching { com.baba.callvault.services.recording.WifiJoinWatch.sync(app) }
        ModeSwitchRunner.enterPhase(app, id, SwitchPhase.RESTORE_BRING_UP, source, ModeSwitchRunner.VOIP_BOUND_MS)
        SwitchBringUp.armVoip(app, sourceUp)
        if (sourceUp) runCatching { com.baba.callvault.system.health.SilentFailureNotifier.clearRecorderUnavailable(app) }
        SwitchLog.line(app, SafeLine.of(SwitchLines.SW_TX_RESTORED, Arg.seq(id.toInt()), Arg.code(source), Arg.flag(sourceUp)))
        return SwitchState.AskingAfterFailure(id, target, source, cause, sourceUp)
    }

    private fun noAnswer() = SwitchCause("NO_ANSWER", R.string.mode_switch_cause_no_answer)
}

/** What [RecorderBackend.completeSwitch] reports to the runner. */
internal data class SwitchRun(
    val teardown: Teardown,
    val connected: Boolean = false,
    val voipArmed: Boolean = false,
    val voipTimedOut: Boolean = false,
    val cause: SwitchCause? = null,
)

/** How the switch's teardown ended (§14.1). Today's `switchTo` returned Unit and ignored the retire's answer. */
internal sealed class Teardown {
    data class Done(val listenerLeftOpen: Boolean = false) : Teardown()
    data class Aborted(val result: ModeSwitchResult, val reason: SafeLine) : Teardown()
}

/** The switch's bring-up and VoIP step, each with its own bound (§14.2, §15.2, §15.4). */
internal object SwitchBringUp {

    /** 📐 The built-in launch cap: about ×2.25 the owner's ~20 s to READY on the OP9, and G06's keep-alive outer bound (§14.2). */
    const val BUILTIN_WAIT_MS = 45_000L
    private const val CALL_SAMPLE_MS = 1_000L

    /** Test seams; production = the binding's own answer window (§14.2) and [BUILTIN_WAIT_MS]. */
    @Volatile internal var shizukuAnswerWaitMs = ShizukuBinding.ANSWER_TIMEOUT_MS
    @Volatile internal var builtinWaitMs = BUILTIN_WAIT_MS

    data class Result(val connected: Boolean, val cause: SwitchCause?)

    fun boundFor(mode: PrivilegedMode): Long =
        if (mode.needsShizuku) ModeSwitchRunner.SHIZUKU_BRING_UP_BOUND_MS else ModeSwitchRunner.BUILTIN_BRING_UP_BOUND_MS

    fun bringUp(app: Context, mode: PrivilegedMode, endEarlyOnCall: Boolean): Result =
        if (mode.needsShizuku) shizuku(app) else builtIn(app, endEarlyOnCall)

    private fun shizuku(app: Context): Result {
        val connected = RecorderBackend.ensureRunning(app, shizukuBindWaitMs = shizukuAnswerWaitMs)
        return Result(connected, if (connected) null else causeOf(RecorderBackend.lastShizukuBind))
    }

    /**
     * §15.4 R2-M1: the launch runs on the process dispatcher while this thread samples the call state once a second. A call → stop
     * waiting at once (the restore helps it); a definitive launch failure ends the launch run itself, so it ends this wait too; the
     * cap is only for a launch still in progress. A launch left running is judged by C107 and the delivery rule when it lands.
     */
    private fun builtIn(app: Context, endEarlyOnCall: Boolean): Result {
        val done = CountDownLatch(1)
        val connected = AtomicReference<Boolean?>(null)
        val waitMs = builtinWaitMs
        Dispatchers.IO.asExecutor().execute {
            try {
                connected.set(RecorderBackend.ensureRunning(app, timeoutMs = waitMs))
            } catch (t: Throwable) {
                connected.set(false)
            } finally {
                done.countDown()
            }
        }
        val deadline = ModeSwitchRunner.clock() + com.baba.callvault.services.recording.PairingProbe.MAX_RUN_MS + 1_000L + waitMs
        while (!done.await(CALL_SAMPLE_MS, TimeUnit.MILLISECONDS)) {
            if (endEarlyOnCall && runCatching { CallActivity.isActive(app) }.getOrDefault(false)) {
                return Result(false, SwitchCause("CALL_STARTED", R.string.mode_switch_cause_call_started))
            }
            if (ModeSwitchRunner.clock() >= deadline) break
        }
        if (connected.get() == true) return Result(true, null)
        return Result(false, readinessCause(app))
    }

    /** The cause in the keep-alive notification's own words (§2.4), read after the attempt. */
    private fun readinessCause(app: Context): SwitchCause = runCatching {
        val notice = ReadinessNoticeText.current(app, ready = false)
        SwitchCause(notice.name, ReadinessNoticeText.downTextNow(app, notice))
    }.getOrDefault(SwitchCause("UNREADABLE", R.string.notif_health_down_generic_text))

    fun causeOf(bind: ShizukuBind?): SwitchCause = when (bind) {
        is ShizukuBind.NotReady -> SwitchCause(bind.code, R.string.mode_switch_cause_not_ready)
        ShizukuBind.StartFailed, ShizukuBind.StaleRetiredOut -> SwitchCause(bind.code, R.string.mode_switch_cause_start_refused)
        else -> SwitchCause(bind?.code ?: "NO_ANSWER", R.string.mode_switch_cause_no_answer)
    }

    /** r2 (L3): how long a VoIP arm waits once for a slot an earlier hung arm still holds, before it tries again. */
    const val VOIP_BUSY_WAIT_MS = 500L

    data class VoipArm(val armed: Boolean, val timedOut: Boolean)

    /** §15.2: the switch's VoIP step, bounded at 5 s. A timeout makes the target "not up" (restore and ask, R3-L1 wording). */
    fun armVoip(app: Context, connected: Boolean): VoipArm {
        if (!connected) return VoipArm(armed = false, timedOut = false)
        if (!runCatching { AppPreferences(app).isVoipRecordingEnabled() }.getOrDefault(false)) return VoipArm(armed = true, timedOut = false)
        val arm = { BoundedCall.run(BoundedName.SWITCH_VOIP_ARM, ModeSwitchRunner.VOIP_CAP_MS) { VoipCaptureController.sync(app) } }
        var r = arm()
        if (r is BoundedResult.Busy) {
            // Busy = an EARLIER arm still holds the slot; this recorder was never asked, so it is not "did not answer". Once more.
            // An interrupt is the switch being told to stop: keep the flag for whoever sent it and skip the second arm (not a timeout, so no restore).
            try {
                Thread.sleep(VOIP_BUSY_WAIT_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                SwitchLog.line(app, SafeLine.of(SwitchLines.SW_TX_VOIP_WAIT_INTERRUPTED))
                return VoipArm(armed = false, timedOut = false)
            }
            r = arm()
        }
        return when (r) {
            is BoundedResult.Done -> VoipArm(r.value, timedOut = false)
            BoundedResult.TimedOut -> VoipArm(armed = false, timedOut = true)
            // Still busy, threw, or no value: not armed (the readiness and VoIP notices say so), never a restore.
            else -> VoipArm(armed = false, timedOut = false)
        }
    }
}
