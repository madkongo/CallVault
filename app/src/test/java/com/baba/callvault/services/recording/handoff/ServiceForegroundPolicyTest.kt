/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Review C110 (re-review): the service leaves the foreground only when no recording and no late finish remain. */
class ServiceForegroundPolicyTest {
    @Test fun `idle with nothing pending may stop`() = assertTrue(ServiceForegroundPolicy.mayLeaveForeground(true, 0))
    @Test fun `a second call that ends first must not stop the service under a file still finishing`() =
        assertFalse(ServiceForegroundPolicy.mayLeaveForeground(true, 1))
    @Test fun `two late finishes keep it up until both are done`() = assertFalse(ServiceForegroundPolicy.mayLeaveForeground(true, 2))
    @Test fun `a recording in progress keeps it up`() = assertFalse(ServiceForegroundPolicy.mayLeaveForeground(false, 0))
}
