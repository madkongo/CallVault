/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.testing

import com.baba.callvault.server.BringUpCaller
import com.baba.callvault.server.RecorderBackend
import org.junit.Assert.assertNull
import org.junit.Test

/** The bring-up caller override is process-wide: a test that sets it must not name the caller for the next test (BabApps rv-g06-d r2). */
class CallerOverrideResetTest {

    @Test
    fun `resetAll puts the caller override back to the stack's own answer`() {
        RecorderBackend.callerOverride = BringUpCaller.CALL_BRING_UP

        SharedStateReset.resetAll()

        assertNull(RecorderBackend.callerOverride)
    }
}
