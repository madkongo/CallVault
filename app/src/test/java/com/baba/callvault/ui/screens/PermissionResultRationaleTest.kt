/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T10 through the decision the permission launcher's callback makes (design W3-G08 §3.4): the screen calls this function, nothing else. */
class PermissionResultRationaleTest {

    @Test fun `a grant never opens App info`() {
        assertFalse(PermissionDenialPolicy.opensAppInfoAfterResult(granted = true, repair = true) { false })
        assertFalse(PermissionDenialPolicy.opensAppInfoAfterResult(granted = true, repair = false) { false })
    }

    @Test fun `first setup opens App info on any denial and never reads the rationale`() {
        var read = false
        assertTrue(PermissionDenialPolicy.opensAppInfoAfterResult(granted = false, repair = false) { read = true; true })
        assertFalse("first setup must not read the rationale", read)
    }

    @Test fun `repair form first denial stays on the screen`() =
        assertFalse(PermissionDenialPolicy.opensAppInfoAfterResult(granted = false, repair = true) { true })

    @Test fun `repair form blocked for good opens App info`() =
        assertTrue(PermissionDenialPolicy.opensAppInfoAfterResult(granted = false, repair = true) { false })

    @Test fun `repair form with an unreadable rationale opens App info`() =
        assertTrue(PermissionDenialPolicy.opensAppInfoAfterResult(granted = false, repair = true) { null })
}
