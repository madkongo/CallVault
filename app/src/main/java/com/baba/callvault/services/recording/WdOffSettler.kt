/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.AutoBlocker
import com.baba.callvault.integrations.adb.LinkChangeAttribution
import com.baba.callvault.integrations.adb.OffAttribution
import com.baba.callvault.integrations.adb.OffMoment
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.integrations.adb.WdOffVerdictLines
import com.baba.callvault.integrations.adb.WdState
import com.baba.callvault.integrations.adb.WifiIdentity
import com.baba.callvault.integrations.adb.WifiLinkChangeTracker
import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.integrations.adb.WirelessDebuggingOffCause
import com.baba.callvault.integrations.adb.WirelessDebuggingReading
import com.baba.callvault.integrations.adb.WirelessDebuggingRefusalLatch
import com.baba.callvault.integrations.adb.WirelessDebuggingSettledVerdict
import com.baba.callvault.system.diagnostics.RecorderLogMarkers
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.utils.AppLogger

/**
 * What the Wireless debugging change handler and the settle step need from the keep-alive service. The service implements it
 * over its own members, so the moved code reads the same state it always did (G04-A0: a pure move, no behaviour change).
 */
internal interface WdChangeHost {
    val applicationContext: Context
    val wdWatch: WdWatchThread
    val linkChanges: WifiLinkChangeTracker
    val refusalLatch: WirelessDebuggingRefusalLatch
    var lastSeenWirelessDebuggingOn: Boolean?
    var lastWirelessDebuggingOnAtMs: Long
    val lastWifiLostAtMs: Long
    fun usesAdb(): Boolean
    fun endBackoff(why: String)
    fun syncShellUsbRead()
    fun postToMain(work: () -> Unit)
    fun updateNotification(ready: Boolean)
    fun isDaemonAlive(): Boolean
    fun maybeRewarm(force: Boolean)
    fun requestAutoBlockerCheck()
    fun isScreenOffOrLocked(): Boolean
    fun wifiLostRecently(): Boolean
}

private const val TAG = RecorderLogMarkers.KEEP_ALIVE_TAG

/** The settle step: looks again once the network has settled and only then attributes a Wireless debugging off to the user. */
internal class WdOffSettler(private val host: WdChangeHost) : Runnable, WdChangeHost by host {

    @Volatile var pendingOffWifiIdentity: String? = null

    /** The screen state read in the observer at the instant of the off (not later), as one immutable value (audit #10). */
    @Volatile var pendingOffMoment: OffMoment? = null


    override fun run() {
        // Cleared only in the finally, after the flag write: a recovery thread must see the marker or the flag, never neither.
        try {
            if (!usesAdb() || wdWatch.stopped) return
            val prefs = AppPreferences(applicationContext)
            // Switched back on during the window: the on branch already handled it.
            when (WirelessDebuggingReading.stateWithRetry(applicationContext, attempts = 3, pauseMs = 700)) {
                WdState.ON -> return
                WdState.UNKNOWN -> {
                    // Cannot tell: no user flag, and no proof that this off was not the user's (unless it is our own).
                    WirelessDebuggingReading.onChangeWithoutReading(applicationContext, WdState.UNKNOWN)
                    return
                }
                // No answer after every retry: the same as unknown. Nothing is concluded; the proof survives only for our own off.
                WdState.NO_INFO -> {
                    WirelessDebuggingReading.onChangeWithoutReading(applicationContext, WdState.NO_INFO)
                    return
                }
                WdState.OFF -> Unit
            }
            // One immutable value: when the off was seen and what the screen was then.
            val moment = pendingOffMoment ?: return
            val offAtMs = moment.atMs
            val lostInWindow = lastWifiLostAtMs != 0L && lastWifiLostAtMs >= offAtMs
            // Who could have tapped? Only a real Wi-Fi network change a second before the off AND a screen that was off or a
            // device that was locked at that moment make it Android's. Screen on with a real change nearby is asked about.
            // Everything else is the user's. The foreground app proves nothing (a Quick Settings tile, adb or Tasker look the same).
            val realChange = linkChanges.evidenceFor(offAtMs)
            val attribution = LinkChangeAttribution.decide(
                screenOffOrLockedAtOff = moment.screenOffOrLocked,
                realNetworkChangeBeforeOff = realChange != null,
            )
            val linkChange = realChange.takeIf { attribution == OffAttribution.ANDROID }
            if (realChange != null) {
                val line = "Wireless debugging switch-off near a real Wi-Fi change ($realChange): screenOffOrLocked=${moment.screenOffOrLocked} → $attribution"
                AppLogger.i(TAG, line)
                runCatching { TransportTimeline.event(applicationContext, line) }
            }
            if (attribution == OffAttribution.ASK_USER) {
                // Stays the user's (the flag is set below); only their "No, turn it back on" lets CallVault switch it on.
                runCatching { SilentFailureNotifier.askWirelessDebuggingTurnedOff(applicationContext) }
                    .onFailure { AppLogger.w(TAG, "Could not post the Wireless debugging question: ${it.message}") }
            }
            val settled = WirelessDebuggingSettledVerdict.of(
                    identityAtOff = pendingOffWifiIdentity,
                    identityNow = WifiIdentity.of(applicationContext),
                    wifiNow = WifiState.of(applicationContext),
                    wifiLostInWindow = lostInWindow,
                    linkChange = linkChange,
                )
            // Proof for the restore rules and the shutdown hook: only an off that is not the user's.
            WirelessDebuggingReading.recordOff(applicationContext, nonUser = WirelessDebuggingReading.isProofOfNonUserOff(settled))
            when (settled) {
                WirelessDebuggingSettledVerdict.USER -> {
                    prefs.setWirelessDebuggingEnabledByUs(false)
                    prefs.setWirelessDebuggingTurnedOffByUser(true)
                    WdOffVerdictLines.settledUser(prefs.isWirelessDebuggingEnforced(), LinkChangeAttribution.REAL_CHANGE_WINDOW_MS)
                        .let { l -> AdbShell.decision(applicationContext, l.site, l.key, l.text) }
                }
                else -> {
                    WdOffVerdictLines.settledAndroid(settled, linkChange?.toString())
                        .let { l -> AdbShell.decision(applicationContext, l.site, l.key, l.text) }
                }
            }
            postToMain { updateNotification(isDaemonAlive()) }
    
        } finally {
            AdbShell.userOffPending.clear()
        }
    }
}
