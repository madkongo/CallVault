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

/** The phone's side of [UsbTurnOff] (BabApps #497): the reads and the write behind the mode dialog's button. Off the main thread. */
internal object UsbTurnOffRunner {

    /** What the dialog says and offers about USB debugging now; only a proven "on" is ever acted on. */
    fun offer(context: Context): UsbTurnOffOffer {
        val prefs = AppPreferences(context)
        return UsbTurnOffOffer.decide(
            usb = runCatching { AdbShell.usbDebuggingState(context) }.getOrDefault(UsbDebuggingState.UNKNOWN),
            ours = UsbOnOwnerStore(context).isOurs(BootCount.now(context)),
            offlineRecordingOn = prefs.isOfflineRecordingEnabled(),
            builtIn = !prefs.getPrivilegedMode().needsShizuku,
        )
    }

    /** Whether the mode dialog offers "Stay paired for good" (BabApps #496): the limit is a real limit and the user has not stayed paired. Off the main thread. */
    fun offerStayPaired(context: Context): Boolean {
        val prefs = AppPreferences(context)
        if (prefs.getPrivilegedMode().needsShizuku) return false
        val answer = prefs.getKeepPairedAnswer()
        if (answer != KeepPairedAnswer.NOT_ASKED && answer != KeepPairedAnswer.KEEP_LIMIT) return false
        val limit = KeepPaired.systemLimit(context).read()
        return limit != null && limit > 0L
    }

    /** The dialog's button: Home's question opens once more at its next resume (a user who never answered is asked by Home anyway). */
    fun requestStayPairedQuestion(context: Context) = PairingClockStore(context).setOfferPending(true)

    /** Commits the mode first, then guards and writes. Only a write that landed (or is proven by the read) clears the owner mark. */
    fun turnOff(context: Context): UsbTurnOff.Result {
        val prefs = AppPreferences(context)
        return UsbTurnOff.run(
            guard = {
                UsbDebuggingOffGuard.decide(turnOn = false, offlineRecordingOn = prefs.isOfflineRecordingEnabled(), wifi = WifiState.of(context))
            },
            commitMode = { WirelessDebuggingModeStore.apply(prefs, WirelessDebuggingMode.DURING_CALLS) },
            write = {
                // Samsung Auto Blocker turns the debugging switches off again at once; a write only restarts the fight (N2-113).
                if (AutoBlocker.isBlocking(context)) {
                    UsbTurnOff.WriteAnswer(written = false, ambiguous = false, refusedForCall = false)
                } else {
                    val r = AdbSettingsWriter.writeUsbDebugging(context, turnOn = false)
                    val seen = if (!r.written && r.ambiguous) AdbShell.usbDebuggingState(context) else null
                    UsbTurnOff.WriteAnswer(
                        written = r.written || r.alreadySet || seen?.isOff == true,
                        ambiguous = r.ambiguous && seen != UsbDebuggingState.ON,
                        refusedForCall = r.outcome == WriteOutcome.REFUSED_CALL,
                    )
                }
            },
            clearOwner = { UsbOnOwnerStore(context).clear() },
        )
    }
}

/** The phone's boot counter; negative when unreadable (so "same boot" is never claimed on a guess). */
internal object BootCount {
    fun now(context: Context): Int = runCatching { android.provider.Settings.Global.getInt(context.contentResolver, "boot_count", -1) }.getOrDefault(-1)
}

/** Who owns a USB debugging that is on after [UsbDebuggingRestorer.turnOn] (BabApps #497). */
internal object UsbOwnerMark {
    enum class Action { MARK_OURS, CLEAR, NONE }

    /** Our automatic write that really landed is ours; an automatic call that found it already on proves nothing; the user's tap makes it theirs. */
    fun afterTurnOn(automatic: Boolean, written: Boolean): Action = when {
        !automatic -> Action.CLEAR
        written -> Action.MARK_OURS
        else -> Action.NONE
    }
}
