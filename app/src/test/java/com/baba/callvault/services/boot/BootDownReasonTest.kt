/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import com.baba.callvault.integrations.adb.WifiState
import org.junit.Assert.assertEquals
import org.junit.Test

/** Audit #13 (C48c): no-Wi-Fi is typed as a reason; BabApps #538 moved the hold itself into the start-up window (StartupWindowPolicyTest). */
class BootDownReasonTest {
    @Test
    fun `no Wi-Fi is typed as NO_WIFI, an unreadable or connected Wi-Fi is not`() {
        assertEquals(BootDownReason.NO_WIFI, BootDownReason.of(WifiState.NOT_CONNECTED))
        assertEquals(BootDownReason.OTHER, BootDownReason.of(WifiState.CONNECTED))
        assertEquals(BootDownReason.OTHER, BootDownReason.of(WifiState.UNKNOWN))
    }
}
