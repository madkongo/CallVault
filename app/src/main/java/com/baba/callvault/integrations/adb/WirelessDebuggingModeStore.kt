/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.data.AppPreferences

/** Reads and writes the choice in its three stored keys, so a choice always sets all three (a leftover "during calls" flag can never outlive a later choice). */
object WirelessDebuggingModeStore {
    fun current(prefs: AppPreferences): WirelessDebuggingMode =
        WirelessDebuggingMode.of(prefs.isWirelessDebuggingEnforced(), prefs.isWirelessDebuggingNeverTurnOff(), prefs.isWirelessDebuggingDuringCalls())

    fun apply(prefs: AppPreferences, mode: WirelessDebuggingMode) {
        prefs.setWirelessDebuggingEnforced(mode.enforced)
        prefs.setWirelessDebuggingNeverTurnOff(mode.neverTurnOff)
        prefs.setWirelessDebuggingDuringCalls(mode.duringCalls)
    }
}
