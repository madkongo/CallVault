/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context

/**
 * Whether a disarm of the off-Wi-Fi listener that had to wait for a call is now due (audit #15, UI-2).
 *
 * Closing the listener restarts adbd and would end the call being recorded (C35), so switching the setting off during
 * a call leaves the port open. It is closed here once the call is over, and only if no call is up then.
 */
object PendingDisarmPolicy {
    enum class Action {
        /** Nothing pending, or a call is still up: look again later. */
        NONE,

        /** Close the listener now. */
        DISARM,

        /** Forget the request without touching adbd: the opt-in is on again, or the listener is already closed. */
        DROP,
    }

    fun decide(pending: Boolean, callUp: Boolean, optInOn: Boolean, listenerOpen: Boolean): Action = when {
        !pending -> Action.NONE
        // Switched on again meanwhile: the listener is wanted, and enabling cleared the request anyway.
        optInOn -> Action.DROP
        // A reboot or another path closed it: restarting adbd for nothing would stop a Shizuku server (C35).
        !listenerOpen -> Action.DROP
        callUp -> Action.NONE
        else -> Action.DISARM
    }
}

/** The pending-disarm request, kept across an app restart (a file of its own, so it is not an exported setting). */
class PendingDisarmStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    val isPending: Boolean get() = prefs.getBoolean(KEY, false)

    fun set() = prefs.edit().putBoolean(KEY, true).apply()

    fun clear() = prefs.edit().remove(KEY).apply()

    private companion object {
        const val FILE = "cv_pending_disarm"
        const val KEY = "pending"
    }
}
