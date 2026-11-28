/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.ShizukuBackend
import com.baba.callvault.utils.AppLogger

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

    private fun say(context: Context, what: String) {
        val line = "Wireless debugging after $REASON: $what"
        AppLogger.i(TAG, line)
        runCatching { TransportTimeline.event(context, line) }
    }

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
        if (state == WdState.OFF) return@synchronized say(context, "already off: nothing to release")
        if (state != WdState.ON) return@synchronized say(context, "kept on: its state cannot be read reliably ($state)")
        when (AdbShell.releaseDecision(context, WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD)) {
            WirelessDebuggingRelease.LEAVE_SETTING_ON -> return@synchronized say(context, "kept on: \"Never turn it off\" is on")
            WirelessDebuggingRelease.LEAVE_USERS_SWITCH -> return@synchronized say(context, "left alone: the switch is the user's, not ours")
            WirelessDebuggingRelease.KEEP_CANNOT_RESTORE -> return@synchronized say(context, "kept on: this build refuses the app's own write, nothing could switch it on again")
            WirelessDebuggingRelease.KEEP_ONLY_TRANSPORT -> return@synchronized say(context, "kept on: it is adbd's only transport")
            WirelessDebuggingRelease.SWITCH_OFF -> Unit
        }
        val shizuku = shizukuProbe()
        val root = shizuku.answers && shizuku.identity.contains("uid=0")
        val usbOn = usbHoldsAdbd(context)
        if (!root && !usbOn) {
            return@synchronized say(context, "kept on: Shizuku is not proven independent of it (shizuku=${shizuku.identity}, USB debugging proven on=false)")
        }
        // Re-checked right before the write, nothing cleared before it.
        if (callUp(context)) return@synchronized say(context, "kept on: a call is in progress (not released later)")
        if (!AppPreferences(context).getPrivilegedMode().needsShizuku) return@synchronized say(context, "kept on: the mode is no longer Shizuku")
        say(context, "release: ours, shizukuRoot=$root, usbProvenOn=$usbOn")
        AdbShell.releaseWirelessDebugging(context, REASON, ownDaemonStillUp = false)
        say(context, "release done: reads ${WirelessDebuggingReading.state(context)}")
    }
}
