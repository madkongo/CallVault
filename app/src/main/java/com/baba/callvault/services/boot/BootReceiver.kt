/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import kotlinx.coroutines.launch
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.services.call.CallMonitorService
import com.baba.callvault.services.call.ForegroundStartGuard
import com.baba.callvault.services.recording.DaemonKeepAliveService
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import com.baba.callvault.utils.safelog.templates.SystemLines

/**
 * On boot, if the user has set up ADB, start a foreground service that re-enables Wireless
 * debugging (if the OEM disabled it) and reconnects so recording works without opening the app.
 */
class BootReceiver : BroadcastReceiver() {
    /** Replaceable in tests. */
    internal var uptimeMs: () -> Long = { SystemClock.elapsedRealtime() }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val uptime = uptimeMs()
        if (!isGenuineBoot(action, uptime)) {
            // Only logged for the action we register for; any other action never reaches here from the manifest.
            if (action == ACTION_QUICKBOOT_POWERON) SetupLog.i(SetupTag.BOOT_RECEIVER, SafeLine.of(SetupLines.BOOT_RECV_IGNORED, Arg.seconds(uptime / 1000)))
            return
        }
        if (action == ACTION_QUICKBOOT_POWERON && RepeatedBootBroadcast.noteQuickBootAndIsRepeat(context)) {
            SetupLog.i(SetupTag.BOOT_RECEIVER, SafeLine.of(SetupLines.BOOT_RECV_QUICKBOOT_REPEAT, Arg.seconds(uptime / 1000)))
            return
        }
        // #463: the first unlock of this boot (BOOT_COMPLETED is delivered after it), confirmed with UserManager. Memory only, no disk here.
        if (action == Intent.ACTION_BOOT_COMPLETED) {
            com.baba.callvault.integrations.adb.FirstUnlock.onBootCompleted(context)
            // N2-019 (G04-E): the user has unlocked. The lock-screen notice goes, the flag for the NEXT locked boot is rewritten, and the calls
            // that started before this unlock are counted, off the main thread.
            LockedBootNotice.cancel(context)
            LockedBootMirror.write(context)
            countCallsBeforeUnlock(context)
        }
        // Android 16 sends BOOT_COMPLETED on the first launch after a force-stop (no reboot): that must not open a new post-boot window.
        // Only past the boot window too: a count an OEM never moves must not cost the first call after a real reboot its window.
        val repeatedBoot = action == Intent.ACTION_BOOT_COMPLETED && RepeatedBootBroadcast.noteAndIsRepeat(context) && uptime > FAKE_BOOT_UPTIME_LIMIT_MS
        // Same reason as the app-start warmup: gating on pairing meant a Shizuku user got NOTHING
        // on boot — no call monitor, no recorder bind — on the one path where a reboot has just
        // stopped Shizuku too.
        if (!AppPreferences(context).isPrivilegedTransportSetUp()) return
        SetupLog.i(SetupTag.BOOT_RECEIVER, SafeLine.of(SetupLines.BOOT_RECV_COMPLETED))
        // BabApps #538: the per-boot start-up window opens now, BEFORE any service starts, so the first bring-up run can never fail ahead of its window (a genuine
        // boot only: a repeat of BOOT_COMPLETED in the same boot finds the window and opens nothing). It is one small file read and one commit, once per boot,
        // in a receiver that runs after the unlock: the one place the window is written on the main thread, and the reason it is committed.
        if (!repeatedBoot) {
            try { StartupWindow.openWindow(context.applicationContext, StartupWindow.OpenedBy.BOOT_RECEIVER) }
            catch (e: Exception) { StartupWindow.say(context, SafeLine.of(SystemLines.SW_OPEN_FAILED, Arg.failure(e))) }
        }
        // Each start on its own: the system may refuse one (a background-start limit), and one refusal must neither
        // crash the receiver nor cost the other two (C57). Refusals go to the always-on log.
        startOrLog(context, "boot connection service", SetupLines.BOOT_RECV_START_FAILED_SERVICE) { AdbConnectionService.start(context) }
        // Hold a live telephony listener for a bounded window so the first call(s) after a reboot are
        // detected in real time, instead of via the post-boot-delayed PHONE_STATE broadcast.
        if (repeatedBoot) SetupLog.i(SetupTag.BOOT_RECEIVER, SafeLine.of(SetupLines.BOOT_RECV_NO_REBOOT))
        else startOrLog(context, "post-boot call monitor", SetupLines.BOOT_RECV_START_FAILED_MONITOR) { CallMonitorService.start(context) }
        // Persistent anchor: keep the recorder daemon warm from boot onward so calls record instantly
        // (and off-Wi-Fi over binder) without a per-call cold-start. Boot grants the FGS-start exemption.
        startOrLog(context, "keep-alive", SetupLines.BOOT_RECV_START_FAILED_KEEP_ALIVE) { DaemonKeepAliveService.startAfterBoot(context) }
        // R5: say once if the phone's own settings can stop calls being recorded. Logs its own outcome; never throws.
        com.baba.callvault.system.health.RecordingRiskNotice.evaluate(
            context, com.baba.callvault.system.health.RecordingRiskNotice.Trigger.BOOT,
        )
    }

    /**
     * Runs [BootUnlockGap] on the process scope (IO); the receiver has already returned by then, so the process is held with goAsync. The hold
     * is bounded at [COUNT_HOLD_MS] ([runHeld]): a call-log provider that ignores its cancellation must not keep the boot broadcast until the
     * system's own deadline.
     */
    private fun countCallsBeforeUnlock(context: Context) {
        val pending = goAsync()
        runHeld(com.baba.callvault.ProcessScope.scope, COUNT_HOLD_MS, finish = { pending?.finish() }, onDeadline = { BootUnlockGap.sayHoldReleased(context) }) { BootUnlockGap.run(context) }
    }

    private fun startOrLog(context: Context, what: String, failed: SetupLines, start: () -> Unit) {
        val outcome = ForegroundStartGuard.attempt(start)
        if (outcome is ForegroundStartGuard.Outcome.Refused) {
            SetupLog.w(SetupTag.BOOT_RECEIVER, SafeLine.of(failed, Arg.failure(outcome.cause)))
            val refused: SafeLine = ForegroundStartGuard.describe("boot $what", outcome.cause, batteryExempt = false)
            runCatching { UsbDebuggingEvents.record(context, refused) }
        }
    }

    companion object {
        /** The boot broadcast is finished this long after the count started, at the latest (the system's own limit is far longer). */
        internal const val COUNT_HOLD_MS = 5_000L

        /**
         * Runs [work] (blocking) on [scope] and calls [finish] exactly once: when the work ends, or after [holdMs], whichever comes first. A second
         * finish of a broadcast throws in the system, so the two are guarded by one flag. A throw from [finish] is ignored (a result already finished).
         * When the deadline is what finished it (the work was still running), [onDeadline] runs once so the hung count leaves a line.
         */
        internal fun runHeld(
            scope: kotlinx.coroutines.CoroutineScope,
            holdMs: Long,
            finish: () -> Unit,
            onDeadline: () -> Unit = {},
            work: suspend () -> Unit,
        ) {
            val finished = java.util.concurrent.atomic.AtomicBoolean(false)
            val finishOnce = { finished.compareAndSet(false, true).also { first -> if (first) runCatching { finish() } } }
            val sayDeadline = { runCatching { onDeadline() } }
            scope.launch { try { work() } finally { finishOnce() } }
            scope.launch { kotlinx.coroutines.delay(holdMs); if (finishOnce()) sayDeadline() }
        }

        private const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"

        /** A vendor "quick boot" broadcast is believed only this soon after the phone started (C57). */
        internal const val FAKE_BOOT_UPTIME_LIMIT_MS = 10 * 60 * 1000L

        /**
         * BOOT_COMPLETED is a protected broadcast only the system can send, however late
         * a slow phone delivers them, so they always count. QUICKBOOT_POWERON is a vendor action that any app can
         * send, so it counts only while the phone has just started.
         */
        internal fun isGenuineBoot(action: String, uptimeMs: Long): Boolean = when (action) {
            Intent.ACTION_BOOT_COMPLETED -> true
            ACTION_QUICKBOOT_POWERON -> uptimeMs < FAKE_BOOT_UPTIME_LIMIT_MS
            else -> false
        }
    }
}
