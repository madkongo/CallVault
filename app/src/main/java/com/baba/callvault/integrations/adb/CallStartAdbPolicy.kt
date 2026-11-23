/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.data.ModeCapability
import com.baba.callvault.data.PrivilegedMode

/**
 * What the local-ADB fallback at a call start may do to the Wireless debugging switch (audit #11, review C72).
 *
 * In Shizuku mode CallVault does not own the debugging switches: a write can restart adbd, which has stopped Shizuku's
 * server before, and the user never asked for it. So the fallback there is only allowed to connect to what is already
 * reachable. That is exactly what the Android 17 no-Wi-Fi rescue uses (C115, GitHub #40): [AdbShell.ensureConnected]
 * first looks for a Wireless debugging port without writing anything, then dials adbd's already-open tcp port
 * ([AdbShell] connectAlreadyOpenPort). Neither needs the switch written, so the rescue keeps working under this guard,
 * and nothing here ever turns on a switch the user did not have on, or re-enables one we did not turn off.
 */
object CallStartAdbPolicy {
    fun mayWriteWirelessDebugging(mode: PrivilegedMode): Boolean =
        ModeCapability.WIRELESS_DEBUGGING_CONTROL.isAvailableIn(mode)
}
