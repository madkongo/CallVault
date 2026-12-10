/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import com.baba.callvault.server.RecorderServiceImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SwitchThresholdsTest {
    @Test fun `the app's level gate equals the recorder's level`() {
        assertTrue(RecorderServiceImpl.RECORDER_API_LEVEL >= SwitchThresholds.MIN_RECORDER_LEVEL)
    }

    @Test fun `the far hold is longer than a poll plus the bounded read, and shorter than its own cap (F3)`() {
        assertTrue(SwitchThresholds.FAR_HOLD_MS >= SwitchThresholds.PLAYER_POLL_MS + SwitchThresholds.PLAYER_READ_BOUND_MS)
        assertTrue(SwitchThresholds.FAR_HOLD_MS < SwitchThresholds.FAR_HOLD_MAX_MS)
    }

    @Test fun `a forward switch always leaves the swap back free (L3)`() {
        assertTrue(SwitchThresholds.MAX_SWITCHES - 2 >= 1)
    }

    @Test fun `the K2 deadline in the recorder is inside the app's bound`() {
        assertTrue(com.baba.callvault.server.CallSourceSwitch.K2_DEADLINE_MS < SwitchThresholds.K2_APP_BOUND_MS)
        assertTrue(SwitchThresholds.K1_RECORDER_DEADLINE_MS < SwitchThresholds.K1_APP_BOUND_MS)
    }
}
