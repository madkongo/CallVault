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
import com.baba.callvault.integrations.adb.UsbDebuggingShellRead
import com.baba.callvault.integrations.adb.WdOffVerdictLines
import com.baba.callvault.integrations.adb.WdState
import com.baba.callvault.integrations.adb.WifiIdentity
import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.integrations.adb.WirelessDebuggingOffCause
import com.baba.callvault.integrations.adb.WirelessDebuggingReading
import com.baba.callvault.integrations.adb.WirelessDebuggingSettledVerdict
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.system.diagnostics.RecorderLogMarkers
import com.baba.callvault.utils.AppLogger

private const val TAG = RecorderLogMarkers.KEEP_ALIVE_TAG

/** Reacts to a change of the Wireless debugging switch (moved out of DaemonKeepAliveService, G04-A0). */
internal class WdChangeHandler(private val host: WdChangeHost, private val settler: WdOffSettler) : WdChangeHost by host {

    /** Runs on the watch thread, never the main looper: it reads through the shell, commits and may wait. */
    fun handle() {
            if (!usesAdb() || wdWatch.stopped) return
            // While a recorder is alive, compare the two reads: a build that hides the switch is learnt as early as it can be.
            runCatching { WirelessDebuggingReading.learnRedaction(applicationContext) }
            // The shell's read where the app's own is redacted (QPR3): with only the hidden read, every off looked like an
            // off-while-already-off and the user's own off was never recorded (BabApps #407 review). No information (busy,
            // hung) is asked again, and changes nothing while it lasts.
            val wdState = WirelessDebuggingReading.stateWithRetry(applicationContext, attempts = 3, pauseMs = 700)
            if (wdWatch.stopped) return
            if (AutoBlocker.noteSwitchEvent(
                    isUsb = false, ownOnWriteRecent = AdbShell.didWeJustSetWirelessDebugging(enabled = true),
                    thisReadsOff = wdState == WdState.OFF, otherReadsOff = AdbShell.usbDebuggingState(applicationContext).isOff,
                )
            ) requestAutoBlockerCheck()
            if (wdState == WdState.UNKNOWN || wdState == WdState.NO_INFO) {
                // Nothing can say which way it went: no verdict, no flag changes. After every retry a "no answer" is the same as
                // a settled "unknown": the proof is dropped, unless the change is our own off.
                WirelessDebuggingReading.onChangeWithoutReading(applicationContext, wdState)
                // The change still moves everything that did not need the reading: a new port, the USB read, the recorder.
                com.baba.callvault.integrations.adb.ConnectPortFinder.onWirelessDebuggingChanged()
                // A real switch change can make a connect service appear, read or not: a backed-off relaunch must not ignore it (#143).
                // No releaseHold here: with no value there is nobody to ask whether the change was ours.
                endBackoff("the Wireless debugging switch changed")
                UsbDebuggingShellRead.forget()
                syncShellUsbRead()
                postToMain {
                    updateNotification(isDaemonAlive())
                    // A launch writes nothing here: the enable gate is unproven, so it only connects over what is already up.
                    if (!isDaemonAlive()) maybeRewarm(force = true)
                }
                return
            }
            val nowOn = wdState == WdState.ON
            val previouslySeenOn = lastSeenWirelessDebuggingOn
            val msSinceLastOn = lastWirelessDebuggingOnAtMs.takeIf { it != 0L }?.let { SystemClock.elapsedRealtime() - it }
            lastSeenWirelessDebuggingOn = nowOn
            if (nowOn) lastWirelessDebuggingOnAtMs = SystemClock.elapsedRealtime()
            // Any switch of Wireless debugging gives adbd a new port, so a port search that failed may run again (#65).
            com.baba.callvault.integrations.adb.ConnectPortFinder.onWirelessDebuggingChanged()
            endBackoff("the Wireless debugging switch changed")
            // A change that is not ours settles who owns the switch after a stale join-toggle marker (review N2).
            if (!AdbShell.didWeJustSetWirelessDebugging(nowOn) && !AdbShell.isOwnJoinToggleInFlight(applicationContext)) com.baba.callvault.integrations.adb.JoinToggleMarker(applicationContext).releaseHold()
            // The value the observer read (the app's own read is redacted on A17 QPR3, #407).
            val on = nowOn
            TransportTimeline.event(applicationContext, "Wireless debugging switch changed → ${if (on) "on" else "off"}")
            // A switch change: what was read or proven described the old switches. On, the app's own read can no longer
            // tell USB debugging, so the recorder's must be fresh now, not at the next tick.
            UsbDebuggingShellRead.forget()
            if (usesAdb()) syncShellUsbRead()
            val prefs = AppPreferences(applicationContext)
            if (on) {
                WirelessDebuggingReading.recordOff(applicationContext, nonUser = false) // on again: the next off starts unaccounted for
                wdWatch.removeCallbacks(settler)
                AdbShell.userOffPending.clear()
                // On again, by anyone: nothing left to respect.
                // Remembered first: a quick revert of this on must put back what the user already had.
                wdUserFlagTracker.onSwitchedOn(prefs.wasWirelessDebuggingTurnedOffByUser(), SystemClock.elapsedRealtime())
                prefs.setWirelessDebuggingTurnedOffByUser(false)
                postToMain { MicOpAutoHeal.onWayBackMayHaveAppeared(applicationContext, MicOpHealPolicy.Trigger.WIRELESS_DEBUGGING_ON) }
                val alive = isDaemonAlive()
                postToMain { updateNotification(alive) }
                // CallVault writes the switch on only from inside a launch or a revival that goes on to launch, so
                // a forced relaunch here would start a second one alongside it — and a relaunch that overruns drops
                // the ADB connection the first is using.
                if (AdbShell.didWeJustSetWirelessDebugging(enabled = true)) return
                // The user's switch. If recording was paused waiting for it, resume now rather than at the next tick.
                if (!alive) postToMain { maybeRewarm(force = true) }
                prefs.setWirelessDebuggingEnabledByUs(false)
                runCatching { SilentFailureNotifier.clearWirelessDebuggingQuestion(applicationContext) }
                // The user acted: a refusal remembered for this network no longer stands (audit #14).
                if (refusalLatch.clear()) AppLogger.i(TAG, "Wireless debugging switched on by hand; the earlier refusal on this network no longer blocks retries")
                AppLogger.i(TAG, "Wireless debugging switched on by hand; it is the user\'s to manage")
                return
            }
            // Off. Only the user's own change may hold CallVault back — Android also writes it off, when it
            // refuses our write on an untrusted network and when Wi-Fi drops.
            val offCause = WirelessDebuggingOffCause.of(
                    // While our own join toggle is in flight an off is ours, however late the shell read delivered it.
                    weJustTurnedItOff = AdbShell.didWeJustSetWirelessDebugging(enabled = false) || AdbShell.isOwnJoinToggleInFlight(applicationContext),
                    weJustTurnedItOn = AdbShell.didWeJustSetWirelessDebugging(enabled = true),
                    wifi = WifiState.of(applicationContext),
                    wifiJustLost = wifiLostRecently(),
                    weJustRestartedAdbd = AdbShell.didWeJustRestartAdbd(),
                    msSinceLastOn = msSinceLastOn,
                    lastSeenOn = previouslySeenOn,
                    // Samsung forces it off together with USB debugging; the user's own tap is not that (BabApps #418). On this watch thread.
                    autoBlockerOff = AutoBlocker.explainsOff(applicationContext),
                    // Some phones write it off while shutting down (BabApps #408): Android's, not the user's.
                    duringShutdown = com.baba.callvault.integrations.adb.ShutdownWindow.isOpen(applicationContext),
                ).also {
                    // Always on (BabApps #419): this verdict is what later makes the enable gate respect the user or not.
                    WdOffVerdictLines.offVerdict(it, msSinceLastOn, previouslySeenOn, WifiState.of(applicationContext), wifiLostRecently())
                        .let { l -> AdbShell.decision(applicationContext, l.site, l.key, l.text) }
                }
            // Only an off that Android or CallVault explains may be switched on again by the restore rules and the shutdown hook.
            WirelessDebuggingReading.recordOff(applicationContext, nonUser = WirelessDebuggingReading.isProofOfNonUserOff(offCause))
            when (offCause) {
                WirelessDebuggingOffCause.OURS -> Unit
                WirelessDebuggingOffCause.ANDROID_REVERTED_AN_ON -> {
                    AppLogger.i(TAG, "Wireless debugging went off within ${WirelessDebuggingOffCause.ANDROID_REVERT_WINDOW_MS} ms of being switched on; Android reverting it, not the user's choice")
                    restoreUserFlagAfterRevert(prefs)
                }
                WirelessDebuggingOffCause.OFF_WHILE_ALREADY_OFF -> {
                    AppLogger.i(TAG, "Wireless debugging off event while the last value seen was already off; an on-off pair, not a user action")
                    restoreUserFlagAfterRevert(prefs)
                }
                WirelessDebuggingOffCause.AFTER_OUR_ADBD_RESTART ->
                    AppLogger.i(TAG, "Wireless debugging went off just after CallVault restarted adbd (another app, such as Shizuku, reacting); not the user's")
                WirelessDebuggingOffCause.ANDROID_NETWORK_CHANGED ->
                    AppLogger.i(TAG, "Wireless debugging went off as the phone left a Wi-Fi network; Android's doing, not the user's")
                WirelessDebuggingOffCause.ANDROID_REFUSED ->
                    AppLogger.i(TAG, "Android switched Wireless debugging off right after we turned it on (network not trusted)")
                WirelessDebuggingOffCause.ANDROID_NO_WIFI ->
                    AppLogger.i(TAG, "Wireless debugging went off with Wi-Fi; Android's doing, not the user's")
                WirelessDebuggingOffCause.ANDROID_SHUTDOWN ->
                    TransportTimeline.event(applicationContext, "Wireless debugging went off while the phone was shutting down; Android's doing, not the user's, so it is not held off after the reboot")
                WirelessDebuggingOffCause.ANDROID_AUTO_BLOCKER ->
                    TransportTimeline.event(applicationContext, "Wireless debugging went off and Samsung Auto Blocker explains it; not the user's, so it is not held off when Auto Blocker clears")
                WirelessDebuggingOffCause.USER -> {
                    // With no location permission BSSID reads as hidden, so identity is the network handle alone; a mesh
                    // roam keeps it. The settle step therefore also asks [linkChanges] for a link change near the off (audit #10).
                    // C99 (OP9): Android can write the switch off a few ms before Wi-Fi is reported gone, which reads
                    // exactly like a tap. So no verdict now: look again once the network has settled, and only then
                    // attribute it to the user (Wi-Fi never dropped, same network). One decision, so it cannot flip.
                    val offAtMs = SystemClock.elapsedRealtime()
                    // A fresh read, not a remembered one, which can be older than the flap that caused this off.
                    settler.pendingOffWifiIdentity = WifiIdentity.of(applicationContext)
                    settler.pendingOffMoment = OffMoment(
                        atMs = offAtMs,
                        screenOffOrLocked = isScreenOffOrLocked(),
                    )
                    AdbShell.userOffPending.start()
                    AppLogger.i(TAG, "Wireless debugging off with Wi-Fi up; waiting ${WirelessDebuggingSettledVerdict.SETTLE_WINDOW_MS} ms before calling it the user's")
                    wdWatch.removeCallbacks(settler)
                    wdWatch.postDelayed(settler, WirelessDebuggingSettledVerdict.SETTLE_WINDOW_MS)
                }
            }
            postToMain { updateNotification(isDaemonAlive()) }
    }

    /**
     * Takes back a "switched off by hand" that was really Wi-Fi going away.
     *
     * Left standing, it held recovery back for good: the keep-alive stands down while the user's switch is
     * respected, and nothing but the user switching it on again cleared it.
     */
    private val wdUserFlagTracker = com.baba.callvault.integrations.adb.WirelessDebuggingUserFlagTracker()

    /**
     * A revert verdict never removes a flag the user already had: the on that was reverted cleared it, so it is put back.
     * The relaunch paths read the flag again at the moment they decide to write the switch, so they see it restored.
     */
    private fun restoreUserFlagAfterRevert(prefs: AppPreferences) {
        val before = prefs.wasWirelessDebuggingTurnedOffByUser()
        val after = wdUserFlagTracker.flagAfterOff(
            WirelessDebuggingOffCause.ANDROID_REVERTED_AN_ON, before, SystemClock.elapsedRealtime(),
        )
        if (after == before) return
        prefs.setWirelessDebuggingTurnedOffByUser(after)
        AppLogger.i(TAG, "Restored 'Wireless debugging turned off by the user' = $after: the on just before was reverted")
    }

}
