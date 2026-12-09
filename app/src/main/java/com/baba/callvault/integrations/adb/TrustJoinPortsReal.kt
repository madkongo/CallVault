/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.os.SystemClock
import android.os.UserManager
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.BssidPrivacy
import com.baba.callvault.server.TrustAllowReply
import com.baba.callvault.server.TrustEntry
import com.baba.callvault.server.TrustSnapshot
import com.baba.callvault.server.WifiTrustWire
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrustLines

/** BabApps #554: the app's [TrustJoinPorts]. Every recorder read goes through [TrustRecorderClient] (bounded, null = no answer). */
internal class TrustJoinPortsReal(context: Context) : TrustJoinPorts {
    private val app = context.applicationContext
    private val prefs = AppPreferences(app)

    override fun gate(): TrustGateFacts = TrustGateFacts(
        standalone = prefs.getPrivilegedMode() == PrivilegedMode.STANDALONE,
        settingOn = prefs.isWifiNetworkAutoApproveEnabled(),
        unlocked = runCatching { app.getSystemService(UserManager::class.java)?.isUserUnlocked == true }.getOrDefault(false),
        inRevertWindow = FirstUnlock.withinRevertWindow(SystemClock.elapsedRealtime()),
        callUp = callUp(),
    )

    private fun callUp(): Boolean =
        runCatching { com.baba.callvault.system.updates.CallInProgressGate.isCallInProgress(app) }.getOrDefault(true)

    override fun bootCount(): Int = FirstUnlock.bootCount(app)
    override fun nowElapsed(): Long = SystemClock.elapsedRealtime()
    override fun snapshot(): TrustSnapshot? = TrustRecorderClient.snapshot()?.also { s -> s.reconnectMode?.let { TrustRunState.lastReconnect = it } }
    override fun identity(): TrustSnapshot? = TrustRecorderClient.identity()
    override fun adbdGuard(): Pair<Boolean?, String?>? = TrustRecorderClient.guard()
    override fun allow(entries: List<TrustEntry>): TrustAllowReply? = TrustRecorderClient.allow(entries)

    override fun approveAndSettle(current: TrustEntry): ApproveEnd = when {
        AdbShell.approveCurrentNetworkIfWanted(app) -> ApproveEnd.APPROVED
        AdbShell.lastWifiApproveSkip != null -> ApproveEnd.ENABLE_GATE
        else -> ApproveEnd.FAILED
    }

    override fun syncOff(current: TrustEntry, allowFirst: Boolean): SyncResult = TrustSync.run(app, current, allowFirst, ::callUp)

    /**
     * R8: the 143 toggle with the allow inserted between its 0 and its 1. The guard and the ping are read again inside
     * mayWriteNow (under the lock, right before the 0); the allow runs only once DISABLE is proven and the server settled.
     */
    override fun toggleWithTrust(current: TrustEntry): TrustToggleEnd {
        var end = TrustToggleEnd.NOT_DONE
        // The runner's toggle is this join's 143 toggle: the relaunch path must not toggle the same join again.
        WifiJoinRecoveryPolicy.shared.markToggled(WifiJoinRecoveryPolicy.shared.current())
        val result = AdbShell.toggleWirelessDebuggingForJoin(
            app,
            mayWriteNow = { !callUp() && TrustRecorderClient.guard()?.first == true },
            callUp = ::callUp,
            trustKey = WifiTrustWire.entry(current),
            betweenOffAndOn = { end = betweenOffAndOn(current) },
        )
        log(SafeLine.of(TrustLines.TW_TOGGLE, Arg.code(result), Arg.code(end)))
        if (end != TrustToggleEnd.TRUSTED) return end
        return if (TrustRecorderClient.snapshot()?.trusted == true) TrustToggleEnd.TRUSTED else TrustToggleEnd.NOT_IN_LIST
    }

    private fun betweenOffAndOn(current: TrustEntry): TrustToggleEnd {
        val budget = AdbShell.JOIN_TOGGLE_OFF_MS + 700L
        var waited = 0L
        var verdict: Boolean? = null
        while (waited <= budget && !callUp()) {
            verdict = TrustRecorderClient.disableProven()?.first
            if (verdict == true) break
            SystemClock.sleep(TrustSync.STEP_MS)
            waited += TrustSync.STEP_MS
        }
        if (callUp()) return TrustToggleEnd.NOT_DONE // a call skips the allow; the 1 is still written by the toggle
        if (verdict != true) {
            log(SafeLine.of(TrustLines.TW_DISABLE_NOT_PROVEN, Arg.ms(waited), Arg.code(Tri.of(verdict))), warn = true)
            return TrustToggleEnd.DISABLE_NOT_PROVEN
        }
        SystemClock.sleep(TrustSync.SETTLE_MS)
        val ok = TrustRecorderClient.allow(listOf(current))?.verified?.firstOrNull() == true
        // Android's own 1 on the 3-argument API: wait for it briefly, the toggle's restore then finds it already set.
        var w = 0L
        while (w < TrustSync.UP_WAIT_MS && TrustRecorderClient.disableProven()?.first == true) { SystemClock.sleep(TrustSync.STEP_MS); w += TrustSync.STEP_MS }
        return if (ok) TrustToggleEnd.TRUSTED else TrustToggleEnd.ALLOW_FAILED
    }

    override fun appLoopback(): Boolean = AdbShell.isLoopbackArmed(app)
    override fun autoBlocking(): Boolean = AutoBlocker.isBlocking(app)

    override fun thirdPartyFresh(): Boolean {
        val last = WdLedger.current().lastChangeIfKnown() ?: return false
        return last.by == WdActor.THIRD_PARTY && SystemClock.elapsedRealtime() - last.atElapsed in 0..THIRD_PARTY_FRESH_MS
    }

    override fun quirkKeptOffWifi(): Boolean = WdKeptOffWifiQuirk.seenThisBoot(FirstUnlock.bootCount(app))

    override fun noteTrusted(entry: TrustEntry) {
        prefs.addApprovedAccessPointKey(BssidPrivacy.key(entry.bssid, prefs.getAccessPointKeySalt()), System.currentTimeMillis())
    }

    override fun noteRun(outcome: TrustOutcome) = TrustRunState.note(outcome, SystemClock.elapsedRealtime())

    override fun log(line: SafeLine, warn: Boolean) {
        if (warn) SetupLog.w(SetupTag.ADB_SHELL, line) else SetupLog.i(SetupTag.ADB_SHELL, line)
        runCatching { TransportTimeline.event(app, line) }
    }

    private companion object {
        /** A third-party change this recent means another tool (Shizuku, a PC) is using the switch: R8 does not touch it. */
        const val THIRD_PARTY_FRESH_MS = 10 * 60_000L
    }
}
