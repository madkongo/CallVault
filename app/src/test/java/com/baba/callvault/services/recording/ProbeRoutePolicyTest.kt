/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeRoutePolicyTest {
    @Test
    fun `a background probe never uses a route that can show the Allow USB debugging prompt`() {
        assertFalse(ProbeRoutePolicy.mayUsePromptingRoutes(isProbe = true, uiForeground = false))
    }

    @Test
    fun `a probe with the UI in the foreground may, so the user can tap Allow`() {
        assertTrue(ProbeRoutePolicy.mayUsePromptingRoutes(isProbe = true, uiForeground = true))
    }

    @Test
    fun `an ordinary launch is not restricted`() {
        assertTrue(ProbeRoutePolicy.mayUsePromptingRoutes(isProbe = false, uiForeground = false))
    }
}
