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
 * Written (with commit(), off the main thread) BEFORE the Wi-Fi-join toggle writes `adb_wifi_enabled=0`, and cleared once the
 * switch is back on and the ownership flags are restored (BabApps item 143 review H2).
 *
 * If the process dies between the two writes, Wireless debugging stays off by our hand and "who turned it on" is wrong
 * (a later "we turned it on" could then turn the user's switch off: the #30 regression). A marker that is still there at the
 * next start says exactly that, and [JoinToggleRecovery] says what to do about it.
 */
class JoinToggleMarker(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** True while a toggle is in flight (or was cut short). */
    fun isPending(): Boolean = prefs.getBoolean(KEY_PENDING, false)

    /** Whether the switch was "enabled by us" before the toggle began; put back exactly when the toggle is undone. */
    fun priorEnabledByUs(): Boolean = prefs.getBoolean(KEY_PRIOR_OURS, false)

    /** Durable before the first write. False when it could not be persisted: the toggle must not start then. */
    fun begin(priorEnabledByUs: Boolean): Boolean =
        prefs.edit().putBoolean(KEY_PENDING, true).putBoolean(KEY_PRIOR_OURS, priorEnabledByUs).commit()

    fun clear(): Boolean = prefs.edit().remove(KEY_PENDING).remove(KEY_PRIOR_OURS).commit()

    private companion object {
        const val FILE = "cv_join_toggle"
        const val KEY_PENDING = "pending"
        const val KEY_PRIOR_OURS = "prior_enabled_by_us"
    }
}

/** What to do about a [JoinToggleMarker] found at start-up or after a failed 1-write. Pure. */
object JoinToggleRecovery {
    enum class Action {
        /** No toggle was in flight. */
        NOTHING,

        /** It was cut short with the switch still off, and the user has not turned it off since: write it back on, restore ownership. */
        SWITCH_ON_AND_RESTORE,

        /** The switch is not off (or the user turned it off meanwhile): only restore ownership and clear the marker. */
        RESTORE_ONLY,
    }

    /** [wdRaw] is the raw `adb_wifi_enabled` read: 0 explicit off, 1 on, null unreadable. */
    fun decide(markerPending: Boolean, wdRaw: Int?, userTurnedOff: Boolean): Action = when {
        !markerPending -> Action.NOTHING
        userTurnedOff -> Action.RESTORE_ONLY
        wdRaw == 0 -> Action.SWITCH_ON_AND_RESTORE
        else -> Action.RESTORE_ONLY
    }
}
