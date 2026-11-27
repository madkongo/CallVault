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
            SwitchLog.line(app, "mode switch id=$id: ended by ${t.javaClass.simpleName}")
            runCatching { DaemonKeepAliveService.start(app, fromSwitch = true) }
            SwitchState.Finished(id, target, SwitchOutcome(ModeSwitchResult.RecorderDidNotStart))
        }
        payOwedKeepAliveStart()
        ModeSwitchRunner.publish(end)
    }

    /**
     * Sweep M1: a keep-alive start skipped during this switch is made up here, once, whatever the exit (the gate and the pre-flight
     * start nothing themselves), for the mode now in effect. Paid before [ModeSwitchRunner.publish], so no next switch can start
     * between. A switch-owned start earlier in the run already paid it. A refusal by Android queues the usual retry inside `start`.
     */
    private fun payOwedKeepAliveStart() {
        if (!ModeSwitchRunner.takeOwedKeepAliveStart()) return
        SwitchLog.line(app, "mode switch id=$id: a keep-alive start skipped during the switch; starting it now")
        runCatching { DaemonKeepAliveService.start(app, fromSwitch = true) }
            .onFailure { SwitchLog.line(app, "mode switch id=$id: the owed keep-alive start threw (${it.javaClass.simpleName})") }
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
            SwitchLog.line(app, "mode switch $from→$target id=$id: refused (${gate.name})")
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
            SwitchLog.line(app, "mode switch id=$id: built-in is not paired; asking before anything is torn down")
            return SwitchState.AskingNotPaired(id, target)
        }
        val status = runCatching { RecorderBackend.shizukuStatus(app) }.getOrNull()
            ?: return finished(ModeSwitchResult.RefusedUnknown).also { SwitchLog.line(app, "mode switch id=$id: Shizuku status unreadable; nothing changed") }
        val result = when (status) {
            ShizukuStatus.READY -> return null
            ShizukuStatus.NOT_INSTALLED -> ModeSwitchResult.ShizukuNotInstalled
            ShizukuStatus.NOT_RUNNING -> ModeSwitchResult.ShizukuNotRunning
            ShizukuStatus.NO_PERMISSION -> ModeSwitchResult.ShizukuNotPermitted.also { ShizukuBackend.requestPermission() }
        }
        SwitchLog.line(app, "mode switch id=$id: Shizuku is ${status.name}; nothing changed")
        return finished(result)
    }

    private fun finishedFrom(run: SwitchRun, from: PrivilegedMode, sourceServing: Boolean): SwitchState {
        val teardown = run.teardown
        if (teardown is Teardown.Aborted) {
            SwitchLog.line(app, "mode switch $from→$target id=$id: aborted at teardown (${teardown.reason})")
            return finished(teardown.result)
        }
        val listener = (teardown as Teardown.Done).listenerLeftOpen
        val up = run.connected && !run.voipTimedOut
        SwitchLog.line(
            app,
            "mode switch $from→$target id=$id: ${if (up) "up" else "not up"} (source serving=$sourceServing, cause=${run.cause?.code ?: "-"})",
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
            SwitchLog.line(app, "mode switch id=$id: the late $target recorder was kept (${kept.name})")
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
        SwitchLog.line(app, "mode switch id=$id: restored $source, up=$sourceUp")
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
    data class Aborted(val result: ModeSwitchResult, val reason: String) : Teardown()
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
        val arm = { BoundedCall.run("cv-switch-voip-arm", ModeSwitchRunner.VOIP_CAP_MS) { VoipCaptureController.sync(app) } }
        var r = arm()
        if (r is BoundedResult.Busy) {
            // Busy = an EARLIER arm still holds the slot; this recorder was never asked, so it is not "did not answer". Once more.
            runCatching { Thread.sleep(VOIP_BUSY_WAIT_MS) }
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
