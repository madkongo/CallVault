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
import com.baba.callvault.integrations.adb.UserWdWish
import com.baba.callvault.integrations.adb.WdActor
import com.baba.callvault.integrations.adb.WdAttribution
import com.baba.callvault.integrations.adb.WdLedger
import com.baba.callvault.integrations.adb.WdWords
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
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.templates.WdLines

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
    fun endBackoff(why: BackoffEnd)
    fun syncShellUsbRead()
    fun postToMain(work: () -> Unit)
    fun updateNotification(ready: Boolean)
    fun isDaemonAlive(): Boolean
    fun maybeRewarm(force: Boolean)
    fun requestAutoBlockerCheck()
    fun isScreenOffOrLocked(): Boolean

    /** True when the screen is off, false when on and unlocked, null when unknown or locked-but-awake (a lock-screen tile may toggle it): never "on and unlocked" by default. */
    fun screenAsleepKnown(): Boolean?
    fun wifiLostRecently(): Boolean
}

private const val TAG = RecorderLogMarkers.KEEP_ALIVE_TAG

/** The settle step: looks again once the network has settled and only then attributes a Wireless debugging off to the user. */
internal class WdOffSettler(private val host: WdChangeHost) : Runnable, WdChangeHost by host {

    @Volatile var pendingOffWifiIdentity: String? = null

    /** What the observer concluded at the off: USER (positive evidence of a tap) or UNKNOWN (nothing explained it). */
    @Volatile var pendingOffCause: WirelessDebuggingOffCause = WirelessDebuggingOffCause.UNKNOWN

    /** The probe saw the user at Settings at the off, and whether it ALSO saw the measured network-change line: an Android settle overrules the user only with that line. */
    @Volatile var pendingUserSeen: Boolean = false
    @Volatile var pendingNetworkLine: Boolean = false

    /** The screen state read in the observer at the instant of the off (not later), as one immutable value (audit #10). */
    @Volatile var pendingOffMoment: OffMoment? = null


    /** The question goes up once per off: "was that you?" (a real network change nearby) or "we cannot tell who did it" (nothing explained it). */
    private fun askOnce(ledger: WdLedger, unknownCause: Boolean) {
        com.baba.callvault.integrations.adb.WdAsking.askOnce(applicationContext, ledger, nobodyKnows = unknownCause)
    }

    /** The off was not explained and the switch can no longer be read: unknown is asked about, never left as "nothing to say". */
    private fun askBecauseUnreadable(ledger: WdLedger) {
        if (pendingOffCause != WirelessDebuggingOffCause.USER && pendingOffCause != WirelessDebuggingOffCause.UNKNOWN) return
        if (ledger.setWishIf(UserWdWish.NONE, UserWdWish.ASKING, SafeLine.of(WdLines.WHY_OFF_NOT_READ_AGAIN)) || ledger.setWishIf(UserWdWish.WANTS_ON, UserWdWish.ASKING, SafeLine.of(WdLines.WHY_OFF_NOT_READ_AGAIN))) {
            askOnce(ledger, unknownCause = true)
        }
    }

    override fun run() {
        // Cleared only in the finally, after the flag write: a recovery thread must see the marker or the flag, never neither.
        try {
            if (!usesAdb() || wdWatch.stopped) return
            val ledger = WdLedger.of(applicationContext)
            // Switched back on during the window: the on branch already handled it.
            when (WirelessDebuggingReading.stateWithRetry(applicationContext, attempts = 3, pauseMs = 700)) {
                WdState.ON -> return
                WdState.UNKNOWN -> {
                    // Cannot tell: no proof that this off was not the user's (unless it is our own), and the off nothing explained is asked about.
                    WirelessDebuggingReading.onChangeWithoutReading(applicationContext, WdState.UNKNOWN)
                    askBecauseUnreadable(ledger)
                    return
                }
                // No answer after every retry: the same as unknown. Nothing is concluded; the proof survives only for our own off.
                WdState.NO_INFO -> {
                    WirelessDebuggingReading.onChangeWithoutReading(applicationContext, WdState.NO_INFO)
                    askBecauseUnreadable(ledger)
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
                val line = SafeLine.of(WdLines.ST_NEAR_REAL_CHANGE, WdWords.linkChange(realChange), Arg.flag(moment.screenOffOrLocked), Arg.code(attribution))
                AppLogger.i(TAG, line.render())
                runCatching { TransportTimeline.event(applicationContext, line) }
            }
            val settled = WirelessDebuggingSettledVerdict.of(
                    identityAtOff = pendingOffWifiIdentity,
                    identityNow = WifiIdentity.of(applicationContext),
                    wifiNow = WifiState.of(applicationContext),
                    wifiLostInWindow = lostInWindow,
                    linkChange = linkChange,
                    // The shutdown broadcast can arrive after the off was seen: asked again here, before any verdict (BabApps #434, N2-033).
                    shutdownOpenNow = com.baba.callvault.integrations.adb.ShutdownWindow.isOpen(applicationContext),
                )
            // Positive evidence of the user overruled by an Android explanation is nobody's verdict: it is asked about.
            // (also the user seen at an Android-explained off: Wi-Fi going after WD does not make the off Android's unless the system log's own line says so)
            val userSeenButAndroidSettled = settled != WirelessDebuggingSettledVerdict.USER &&
                (pendingOffCause == WirelessDebuggingOffCause.USER || (pendingUserSeen && !pendingNetworkLine))
            // Proof for the restore rules and the shutdown hook: only an off that is not the user's, and not one the user was seen making.
            WirelessDebuggingReading.recordOff(applicationContext, nonUser = WirelessDebuggingReading.isProofOfNonUserOff(settled) && !userSeenButAndroidSettled)
            val newWish = WdAttribution.wishAfterSettle(pendingOffCause, settled, ledger.wish, userSeenOverruled = userSeenButAndroidSettled)
            if (newWish != ledger.wish) ledger.setWish(newWish, SafeLine.of(WdLines.WHY_OFF_SETTLED, Arg.code(settled)))
            if (settled != WirelessDebuggingSettledVerdict.USER) {
                ledger.recordChange(0, if (userSeenButAndroidSettled) WdActor.UNKNOWN else WdActor.ANDROID, "off settled: ${settled.name}")
            }
            // Only a settled off that may be the user's is asked about; an off Android settled posts nothing and leaves the wish alone.
            if (attribution == OffAttribution.ASK_USER && settled == WirelessDebuggingSettledVerdict.USER) {
                // Screen on with a real network change nearby: the user may have tapped. Asked; "turn it back on" is the user's answer.
                // Until they answer, nothing switches it on: the wish is at least ASKING.
                if (ledger.wish == UserWdWish.NONE || ledger.wish == UserWdWish.WANTS_ON) ledger.setWish(UserWdWish.ASKING, SafeLine.of(WdLines.WHY_WIFI_NEAR_OFF))
                askOnce(ledger, unknownCause = false)
            }
            when {
                settled == WirelessDebuggingSettledVerdict.USER && newWish == UserWdWish.WANTS_OFF -> WdOffVerdictLines.settledUser(AppPreferences(applicationContext).isWirelessDebuggingEnforced(), LinkChangeAttribution.REAL_CHANGE_WINDOW_MS)
                    .let { l -> AdbShell.decision(applicationContext, l.site, l.key, l.text) }
                newWish == UserWdWish.ASKING && (settled == WirelessDebuggingSettledVerdict.USER || userSeenButAndroidSettled) -> {
                    WdOffVerdictLines.settledUnknown().let { l -> AdbShell.decision(applicationContext, l.site, l.key, l.text) }
                    // A NEW unknown off is a new question, even if an older one is still up; the rate limit in WdAsking keeps a burst to one.
                    if (pendingOffCause == WirelessDebuggingOffCause.UNKNOWN || userSeenButAndroidSettled) ledger.resetAsked()
                    // Nothing proves who switched it off, so nothing is written. Asked now, while the recorder may still be alive.
                    askOnce(ledger, unknownCause = true)
                }
                else -> WdOffVerdictLines.settledAndroid(settled, linkChange)
                    .let { l -> AdbShell.decision(applicationContext, l.site, l.key, l.text) }
            }
            postToMain { updateNotification(isDaemonAlive()) }
    
        } finally {
            AdbShell.userOffPending.clear()
        }
    }
}
