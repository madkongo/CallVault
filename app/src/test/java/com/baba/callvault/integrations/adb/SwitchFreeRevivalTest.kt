/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Test

/** A switch-free launch never writes adb_wifi_enabled, off or on. */
class SwitchFreeRevivalTest {
    @Test
    fun `a switch-free launch turns every revival that writes the switch into nothing`() {
        for (r in listOf(AdbdRevival.CYCLE_WIRELESS_DEBUGGING, AdbdRevival.ENABLE_WIRELESS_DEBUGGING)) {
            assertEquals("$r", AdbdRevival.NOTHING, AdbdRevivalPolicy.forSwitchFreeLaunch(r, enableAllowed = false))
        }
    }

    @Test
    fun `revivals that write nothing pass through unchanged`() {
        for (r in AdbdRevival.values().filter { it != AdbdRevival.CYCLE_WIRELESS_DEBUGGING && it != AdbdRevival.ENABLE_WIRELESS_DEBUGGING }) {
            assertEquals("$r", r, AdbdRevivalPolicy.forSwitchFreeLaunch(r, enableAllowed = false))
        }
    }

    @Test
    fun `an ordinary launch is untouched`() {
        for (r in AdbdRevival.values()) assertEquals("$r", r, AdbdRevivalPolicy.forSwitchFreeLaunch(r, enableAllowed = true))
    }
}
