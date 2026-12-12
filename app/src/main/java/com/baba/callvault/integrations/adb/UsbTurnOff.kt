/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.utils.DurablePrefs

/**
 * Whether CallVault's own automatic write is what turned USB debugging on (BabApps #497, design E2 §2). Only then is it CallVault's to offer
 * to turn off again ("only undo switches we set"). Boot-scoped on purpose: after a reboot nothing proves who set it, and "not ours" is the safe side.
 */
@DurablePrefs(offMain = "written by the restorer's worker and the Settings tap's IO scope; reads are small")
internal class UsbOnOwnerStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun isOurs(bootCount: Int): Boolean = bootCount >= 0 && prefs.getInt(KEY_BOOT, NONE) == bootCount

    fun markOurs(bootCount: Int) {
        if (bootCount < 0) return
        prefs.edit().putInt(KEY_BOOT, bootCount).commit()
    }

    fun clear() {
        prefs.edit().remove(KEY_BOOT).commit()
    }

    private companion object {
        const val FILE = "cv_usb_on_owner"
        const val KEY_BOOT = "ours_boot"
        const val NONE = -1
    }
}

/** What the mode's dialog shows about USB debugging (BabApps #497). Only a PROVEN on is ever acted on. */
internal enum class UsbTurnOffOffer {
    NONE,

    /** [Turn off USB debugging]: it is on and CallVault turned it on. */
    OFFER,

    /** It is on and the user set it: the dialog says where to turn it off. */
    EXPLAIN_NOT_OURS,

    /** Ours and on, but off-Wi-Fi recording is on: its listener must be closed first, so the button waits ("after off-Wi-Fi recording is off"). */
    WAIT_FOR_OFFLINE_OFF;

    companion object {
        fun decide(usb: UsbDebuggingState, ours: Boolean, offlineRecordingOn: Boolean, builtIn: Boolean): UsbTurnOffOffer = when {
            !builtIn || !usb.isOn -> NONE
            !ours -> EXPLAIN_NOT_OURS
            offlineRecordingOn -> WAIT_FOR_OFFLINE_OFF
            else -> OFFER
        }
    }
}

/**
 * The turn-off, in the order the design fixes (E2 §2): the mode is committed first (so a restorer in the mode cannot undo the off), then the
 * guard (off-Wi-Fi recording, no way in), then the write, and the owner mark is cleared only once the off is proven to have landed.
 */
internal object UsbTurnOff {
    enum class Result { TURNED_OFF, GUARD_REFUSED, REFUSED_CALL, UNCONFIRMED, FAILED }

    /** The writer's answer, reduced to the three facts the run needs. */
    data class WriteAnswer(val written: Boolean, val ambiguous: Boolean, val refusedForCall: Boolean)

    fun run(guard: () -> UsbDebuggingOff, commitMode: () -> Unit, write: () -> WriteAnswer, clearOwner: () -> Unit): Result {
        commitMode()
        if (guard() != UsbDebuggingOff.PROCEED) return Result.GUARD_REFUSED
        val answer = write()
        return when {
            answer.written -> { clearOwner(); Result.TURNED_OFF }
            answer.refusedForCall -> Result.REFUSED_CALL
            answer.ambiguous -> Result.UNCONFIRMED
            else -> Result.FAILED
        }
    }
}

/**
 * How the keep-alive reacts to USB debugging going off, in "only during calls" (BabApps #497). Between calls the mode wants adbd down, so a
 * user's off is not a window to restore, repair or restart a recorder for. During a call, or when the call state cannot be read, the ordinary
 * reaction stays: a recorder may be at risk.
 */
internal object UsbOffReaction {
    enum class Reaction { ORDINARY, LEAVE_ALONE_IN_MODE }

    fun decide(duringCallsMode: Boolean, callUp: Boolean?): Reaction =
        if (duringCallsMode && callUp == false) Reaction.LEAVE_ALONE_IN_MODE else Reaction.ORDINARY
}
