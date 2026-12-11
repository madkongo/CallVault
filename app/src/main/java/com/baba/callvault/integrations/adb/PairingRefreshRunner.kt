/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Trigger
import com.baba.callvault.services.recording.PairingProbeGate
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines

/** The phone's reads for the refresh rules (BabApps #496, design E2 §1.3); every read answers "unknown" rather than throwing. */
internal class PairingRefreshEnvReal(private val context: Context, private val clock: PairingClock, private val urgent: Boolean = false) : RefreshEnv {
    private val trustStore = DuringCallsTrustStore(context)

    private fun limitMs(): Long? = KeepPaired.systemLimit(context).read()

    private fun callBusy(): Boolean = runCatching { CallBlockReason.nowInLock(context) != null }.getOrDefault(true)

    private fun wifiConnected(): Boolean = WifiState.of(context) == WifiState.CONNECTED

    private fun trusted(): Boolean = trustStore.trustOf(DuringCallsTrustStore.hashOfCurrent(context)) == DuringCallsWdPolicy.Trust.TRUSTED

    private fun blocked(): Boolean =
        AutoBlocker.cachedVerdict().blocking || AdbSettingsWriter.appWriteState(context) == AppWriteState.BLOCKED

    private fun ledgerOurs(): Boolean = runCatching { WdLedger.of(context).mayReleaseOwnOn }.getOrDefault(false)

    override fun inputs(trigger: Trigger, read: PairingRead?): PairingRefreshPolicy.Inputs {
        val memory = KeepPaired.memory(context)
        val wd = runCatching { WirelessDebuggingReading.state(context) }.getOrDefault(WdState.UNKNOWN)
        val ours = ledgerOurs()
        return PairingRefreshPolicy.Inputs(
            modeActive = DuringCallsWd.isActive(context),
            trigger = trigger,
            limitMs = limitMs(),
            keepPaired = memory.answer(),
            stayPairedWritten = memory.answer() == KeepPairedAnswer.STAY_PAIRED && memory.originalMs() != null,
            pairingLost = PairingLoss.isLost(context),
            read = read,
            ineffectiveHops = clock.ineffectiveHops(),
            lastKeyAuthWall = clock.lastKeyAuthWall(),
            nowWall = nowWall(),
            lastTryWall = clock.lastTryWall(),
            callBusy = callBusy(),
            gateRefuses = trigger == Trigger.ALARM && DuringCallsWd.whileOwnEnableAllowed { AdbShell.pairingGateRefuses(context) },
            wifiConnected = wifiConnected(),
            networkTrusted = trusted(),
            blocked = blocked(),
            wdOnNotOurs = wd == WdState.ON && !ours,
            wdUnknownNotOurs = wd == WdState.UNKNOWN && !ours,
            offlineRecordingOn = AppPreferences(context).isOfflineRecordingEnabled(),
            failedHops = clock.failedHops(),
            networkKnownUntrusted = DuringCallsTrustStore.hashOfCurrent(context)?.let { it in clock.untrustedNetworks() } ?: false,
        )
    }

    override fun closeInputs(): PairingClosePass.Inputs {
        val wd = runCatching { WirelessDebuggingReading.state(context) }.getOrDefault(WdState.UNKNOWN)
        return PairingClosePass.Inputs(
            modeActive = DuringCallsWd.isActive(context),
            marker = clock.marker(),
            bootCount = runCatching { BootCount.now(context) }.getOrDefault(-1),
            callBusy = callBusy(),
            wifiConnected = wifiConnected(),
            networkTrusted = trusted(),
            adbdUp = AdbShell.adbdState() == AdbdState.RUNNING,
            gateRefuses = DuringCallsWd.whileOwnEnableAllowed { AdbShell.pairingGateRefuses(context) },
            blocked = blocked(),
            wdOnNotOurs = wd == WdState.ON && !ledgerOurs(),
            lastTryWall = clock.lastTryWall(),
            nowWall = nowWall(),
            offlineRecordingOn = AppPreferences(context).isOfflineRecordingEnabled(),
            closeTries = clock.closeTries(),
            urgent = urgent,
        )
    }

    override fun readTruth(): PairingRead = PairingTruthReaders.real(context).read()

    override fun nowWall(): Long = System.currentTimeMillis()

    override fun effectiveLimitMs(): Long = limitMs()?.takeIf { it > 0L } ?: PairingRefreshPolicy.ANDROID_DEFAULT_LIMIT_MS

    override fun rearmAt(wall: Long) {
        clock.setPlannedAt(wall)
        PairingAlarm.set(context, wall)
    }

    override fun cancelAlarm() {
        clock.setPlannedAt(0L)
        PairingAlarm.cancel(context)
    }

    override fun say(key: String, line: SafeLine) = DuringCallsWd.say(context, key, line)

    override fun postNotice(deadlineWall: Long, kind: NoticeKind) {
        runCatching { com.baba.callvault.system.health.SilentFailureNotifier.noteCannotRefreshPairing(context, deadlineWall, textRes(kind)) }
            .onFailure { say("notice-failed", SafeLine.of(WdLines.DC_NOTICE_FAILED, Arg.cls(it))) }
    }

    private fun textRes(kind: NoticeKind): Int = when (kind) {
        NoticeKind.EXACT -> com.baba.callvault.R.string.g04e2_pairing_notice_text
        NoticeKind.MAY_UNCONFIRMED -> com.baba.callvault.R.string.g04e2_pairing_notice_may_text
        NoticeKind.MAY_NOT_REFRESHED -> com.baba.callvault.R.string.g04e2_pairing_notice_may_skipped_text
    }

    override fun postUndatedNotice() {
        runCatching { com.baba.callvault.system.health.SilentFailureNotifier.noteCannotRefreshPairingUndated(context) }
            .onFailure { say("notice-failed", SafeLine.of(WdLines.DC_NOTICE_FAILED, Arg.cls(it))) }
    }

    override fun clearNotice() = com.baba.callvault.system.health.SilentFailureNotifier.clearCannotRefreshPairing(context)
}

/** The entry the worker calls (BabApps #496): takes the probe gate, builds the phone's steps and env, runs one pass, and always gives the gate back. */
internal object PairingRefreshRunner {

    suspend fun run(context: Context, trigger: Trigger) {
        val app = context.applicationContext
        if (!DuringCallsWd.isActive(app)) return
        val gate = PairingProbeGate.shared
        if (!gate.tryStart()) {
            DuringCallsWd.say(app, "refresh-busy", SafeLine.of(WdLines.PR_SKIP, Arg.code(PairingRefreshPolicy.Verdict.CALL)))
            return
        }
        val steps = PairingHopRealSteps(app, DuringCallsWd.signalToken(), gate)
        try {
            val clock = PairingClockStore(app)
            PairingRefresh.run(trigger, PairingRefreshEnvReal(app, clock), steps, clock)
        } finally {
            steps.finishGate()
        }
    }

    /**
     * Closes a leftover listener, opens nothing. Cheap when there is none (one preference read). Asked by every worker pass and, since round 2, by
     * a network change or loss and by the process start, whatever the mode ([PairingClosePass.decide] keeps the mode and the trusted-Wi-Fi rule for
     * a pass that must switch Wireless debugging on; closing over loopback needs neither).
     */
    suspend fun closeOnly(context: Context, trigger: CloseTrigger = CloseTrigger.PASS) {
        val app = context.applicationContext
        val clock = PairingClockStore(app)
        if (clock.marker().stage != HopStage.ARM_SENT) return
        // Once per process (the start's own ask). The count is NOT reset here: a stood-down pass keeps its slow tries, and the user is told once.
        if (trigger == CloseTrigger.PROCESS_START && !processStartHandled.compareAndSet(false, true)) return
        val gate = PairingProbeGate.shared
        val env = PairingRefreshEnvReal(app, clock, urgent = trigger.urgent)
        if (!gate.tryStart()) {
            // Another pass holds the gate: not a verdict, so the retry is planned, never a bare return (G04-E2 r5).
            PairingRefresh.replanAfterBusyGate(env, clock)
            return
        }
        val steps = PairingHopRealSteps(app, DuringCallsWd.signalToken(), gate)
        try {
            PairingRefresh.closeOnly(env, steps, clock)
        } finally {
            steps.finishGate()
        }
        // A switch change can be seen before adbd reports running: one more look a moment later (G04-E2 r5). The look is not a switch change itself.
        if (shouldRecheckClose(trigger, AdbShell.adbdState(), clock.marker().stage == HopStage.ARM_SENT)) {
            kotlinx.coroutines.delay(CLOSE_RECHECK_MS)
            closeOnly(app, CloseTrigger.RECHECK)
        }
    }

    /** How long after a switch change a close that found adbd not running looks again. */
    const val CLOSE_RECHECK_MS = 3_000L

    /** A SWITCH_CHANGED close that left the marker set while adbd was not (yet) running is asked again once. */
    internal fun shouldRecheckClose(trigger: CloseTrigger, adbd: AdbdState, markerStillSet: Boolean): Boolean =
        trigger == CloseTrigger.SWITCH_CHANGED && markerStillSet && adbd != AdbdState.RUNNING

    /** [urgent]: the exposure has just changed (a network, a switch, the app opening), so the stood-down spacing is 5 minutes, not an hour. */
    enum class CloseTrigger(val urgent: Boolean) {
        PASS(false), NETWORK(true), PROCESS_START(true), SCREEN_ON(true),

        /** USB debugging or Wireless debugging was switched (round 5): adbd may just have come up. */
        SWITCH_CHANGED(true),

        /** The app was opened (round 5): the keep-alive may be dead and the mode away. */
        APP_START(true),

        /** The look a moment after a [SWITCH_CHANGED] close that found adbd not running (G04-E2 r5); it never asks for another. */
        RECHECK(true),
    }

    private val processStartHandled = java.util.concurrent.atomic.AtomicBoolean(false)

    /** After a reboot, a clock change or an update: the alarm is planned again whatever the stored plan says (BabApps #496, round 1b). */
    fun replan(context: Context) {
        val app = context.applicationContext
        if (!DuringCallsWd.isActive(app)) return
        val clock = PairingClockStore(app)
        PairingRefresh.plan(PairingRefreshEnvReal(app, clock), clock, force = true)
    }

    /** Plans the alarm from what is known without a connection (one policy read, no I/O beyond preferences and settings). */
    fun plan(context: Context) {
        val app = context.applicationContext
        if (!DuringCallsWd.isActive(app)) return
        val clock = PairingClockStore(app)
        PairingRefresh.plan(PairingRefreshEnvReal(app, clock), clock)
    }
}
