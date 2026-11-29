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
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import com.baba.callvault.utils.safelog.templates.WdLines

/**
 * BabApps #424: leaving built-in mode for Shizuku mode used to leave Wireless debugging ON when CallVault itself had switched it on.
 * Acts ONLY at the moment of the switch and ONLY on proof; anything unproven keeps the switch on and says why (leaving our own
 * switch on is allowed; switching off the user's, or one Shizuku lives on, is not). No later retry: ownership is not tracked in
 * Shizuku mode, so a late release could take the user's switch.
 * Release needs ALL of, checked under one lock right before the write: no call; Wireless debugging reads on by a trustworthy read;
 * it is ours ([AdbShell.releaseDecision]: ours, not held as the user's, never-turn-off off, not KEEP_CANNOT_RESTORE); the mode is
 * still Shizuku; and Shizuku is proven not to need it (answers as root, uid 0) or USB debugging is proven on (adbd stays up).
 */
object ModeChangeWdRelease {

    private const val TAG = "CV:ModeWdRelease"
    private const val REASON = "the mode change to Shizuku"
    private val lock = Any()

    @Volatile internal var shizukuProbe: () -> ShizukuProbe = { ShizukuBackend.probe() }
    @Volatile internal var usbHoldsAdbd: (Context) -> Boolean = { AdbShell.usbDebuggingState(it).isOn }
    @Volatile internal var callUp: (Context) -> Boolean = { ctx ->
        // Unreadable counts as a call: switching Wireless debugging during one costs a recording.
        runCatching { com.baba.callvault.system.updates.CallInProgressGate.isCallInProgress(ctx) }.getOrDefault(true)
    }

    private fun say(context: Context, what: SafeLine) {
        val line = SafeLine.of(WdLines.MCWR_SAY, Arg.line(what))
        AppLogger.i(TAG, line.render())
        runCatching { TransportTimeline.event(context, line) }
    }

    private fun say(context: Context, what: WdLines, vararg args: Arg) = say(context, SafeLine.of(what, *args))

    /** Called by the mode change itself, after the new mode is saved. */
    fun onEnteredShizukuMode(context: Context) {
        // Another tool holds the switch from here: the ledger's last change goes stale, and ownership must be proved again when built-in mode returns.
        WdLedger.of(context).markLeftBuiltIn()
        try { releaseOwnOn(context) } finally {
            // Armed only after our own release write, so that write is not counted as a change made while away.
            WdAwayWatch.ensure(context)
        }
    }

    private fun releaseOwnOn(context: Context) = synchronized(lock) {
        val state = WirelessDebuggingReading.state(context)
        if (state == WdState.OFF) return@synchronized say(context, WdLines.MCWR_ALREADY_OFF)
        if (state != WdState.ON) return@synchronized say(context, WdLines.MCWR_KEPT_UNREADABLE, Arg.code(state))
        when (AdbShell.releaseDecision(context, WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD)) {
            WirelessDebuggingRelease.LEAVE_SETTING_ON -> return@synchronized say(context, WdLines.MCWR_KEPT_NEVER_OFF)
            WirelessDebuggingRelease.LEAVE_USERS_SWITCH -> return@synchronized say(context, WdLines.MCWR_LEFT_USERS)
            WirelessDebuggingRelease.KEEP_CANNOT_RESTORE -> return@synchronized say(context, WdLines.MCWR_KEPT_CANNOT_RESTORE)
            WirelessDebuggingRelease.KEEP_ONLY_TRANSPORT -> return@synchronized say(context, WdLines.MCWR_KEPT_ONLY_TRANSPORT)
            WirelessDebuggingRelease.SWITCH_OFF -> Unit
        }
        val shizuku = shizukuProbe()
        val root = shizuku.answers && shizuku.identity.contains("uid=0")
        val usbOn = usbHoldsAdbd(context)
        if (!root && !usbOn) {
            return@synchronized say(context, WdLines.MCWR_KEPT_SHIZUKU_NOT_INDEPENDENT, AdbWords.shizukuIdentity(shizuku.identity))
        }
        // Re-checked right before the write, nothing cleared before it.
        if (callUp(context)) return@synchronized say(context, WdLines.MCWR_KEPT_CALL)
        if (!AppPreferences(context).getPrivilegedMode().needsShizuku) return@synchronized say(context, WdLines.MCWR_KEPT_MODE_CHANGED)
        say(context, WdLines.MCWR_RELEASE, Arg.flag(root), Arg.flag(usbOn))
        AdbShell.releaseWirelessDebugging(context, REASON, ownDaemonStillUp = false)
        say(context, WdLines.MCWR_RELEASE_DONE, Arg.code(WirelessDebuggingReading.state(context)))
    }
}
