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
import com.baba.callvault.server.ShizukuBackend
import com.baba.callvault.utils.AppLogger

/**
 * BabApps #424: leaving built-in mode for Shizuku mode used to leave Wireless debugging ON when CallVault itself had switched it on.
 * That switch is ours, so it goes back through the normal release ([AdbShell.releaseWirelessDebugging], with its rules: the user's
 * "never turn it off", a switch that is the user's, a call in progress), with two additions that belong to this moment:
 *  - our own daemon is gone, so "it is the only transport" no longer holds adbd up for anything of ours;
 *  - a Shizuku server that is running and not root (uid 2000, started over Wireless debugging) may live on that adbd, so while USB
 *    debugging does not hold adbd up the switch stays on. Probed, not guessed: an answering server whose identity cannot be read is kept too.
 * During a call nothing is written: the release is remembered and retried by the keep-alive tick once the call is over.
 * Every decision goes to the always-on timeline.
 */
object ModeChangeWdRelease {

    private const val TAG = "CV:ModeWdRelease"
    private const val PREFS = "cv_wd_mode_release"
    private const val KEY_PENDING = "pending"
    private const val REASON = "the mode change to Shizuku"

    @Volatile internal var shizukuProbe: () -> ShizukuProbe = { ShizukuBackend.probe() }
    @Volatile internal var usbHoldsAdbd: (Context) -> Boolean = { AdbShell.usbDebuggingState(it).isOn }
    @Volatile internal var callUp: (Context) -> Boolean = { ctx ->
        // Unreadable counts as a call: switching Wireless debugging during one costs a recording.
        runCatching { com.baba.callvault.system.updates.CallInProgressGate.isCallInProgress(ctx) }.getOrDefault(true)
    }

    /** Called by the mode change itself, after the new mode is saved. */
    fun onEnteredShizukuMode(context: Context) = decideAndAct(context)

    /** Keep-alive tick: finishes a release that waited for a call. Cheap when nothing is pending. */
    fun retryIfPending(context: Context) {
        if (!isPending(context)) return
        if (!AppPreferences(context).getPrivilegedMode().needsShizuku) {
            setPending(context, false)
            say(context, "dropped the waiting release: the mode is no longer Shizuku")
            return
        }
        decideAndAct(context)
    }

    internal fun isPending(context: Context): Boolean =
        runCatching { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PENDING, false) }.getOrDefault(false)

    private fun setPending(context: Context, pending: Boolean) {
        runCatching { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_PENDING, pending).commit() } // survives a process kill
    }

    private fun say(context: Context, what: String) {
        val line = "Wireless debugging after $REASON: $what"
        AppLogger.i(TAG, line)
        runCatching { TransportTimeline.event(context, line) }
    }

    private fun decideAndAct(context: Context) {
        val ourDaemonGone = WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD
        when (val release = AdbShell.releaseDecision(context, ourDaemonGone)) {
            WirelessDebuggingRelease.LEAVE_SETTING_ON -> return finish(context, "left on: \"Never turn it off\" is on")
            WirelessDebuggingRelease.LEAVE_USERS_SWITCH -> return finish(context, "left alone: the switch is the user's, not ours")
            WirelessDebuggingRelease.KEEP_CANNOT_RESTORE -> return finish(context, "kept on: this build refuses the app's own write, so nothing could switch it on again")
            WirelessDebuggingRelease.KEEP_ONLY_TRANSPORT -> return finish(context, "kept on: it is adbd's only transport")
            WirelessDebuggingRelease.SWITCH_OFF -> Unit
        }
        if (callUp(context)) {
            setPending(context, true)
            say(context, "a call is in progress: not touching the switch, releasing it once the call is over")
            return
        }
        val shizuku = shizukuProbe()
        val usbKeepsAdbd = usbHoldsAdbd(context)
        if (shizuku.answers && !shizuku.identity.contains("uid=0") && !usbKeepsAdbd) {
            return finish(context, "kept on: Shizuku answers (${shizuku.identity}) and may run on the adbd that Wireless debugging holds up; USB debugging does not")
        }
        finish(context, "release: ours, nothing needs it (shizuku=${shizuku.identity}, usbHoldsAdbd=$usbKeepsAdbd)")
        AdbShell.releaseWirelessDebugging(context, REASON, ownDaemonStillUp = false)
    }

    private fun finish(context: Context, what: String) {
        setPending(context, false)
        say(context, what)
    }
}
