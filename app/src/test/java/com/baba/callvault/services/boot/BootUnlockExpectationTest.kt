/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N2-019 (design W3-G07 §4.3, "so the two cannot drift"): the calls the unlock notice counts as "expected to be recorded" and the calls
 * Home's gap sweep judges are decided by ONE function, [com.baba.callvault.data.health.ExpectState]. Two readings of the same switches
 * drifted once already (the notice ignored "phone calls" and told a VoIP-only user about carrier calls).
 */
class BootUnlockExpectationTest {
    private fun main(path: String) = File("src/main/java/com/baba/callvault/$path").readText()

    @Test fun `the unlock count and the Home sweep both read the settings through ExpectState`() {
        assertTrue(main("services/boot/BootUnlockGap.kt").contains("ExpectState.fromPreferences("))
        assertTrue(main("ui/viewmodels/HomeSetupSweep.kt").contains("ExpectState.fromPreferences("))
    }

    @Test fun `the unlock count does not read the recording switches itself`() {
        val src = main("services/boot/BootUnlockGap.kt")
        listOf("isAutoRecordIncomingEnabled", "isAutoRecordOutgoingEnabled", "isCarrierRecordingEnabled", "getRecordingState").forEach {
            assertFalse("BootUnlockGap reads $it itself; it must go through ExpectState", src.contains("$it("))
        }
    }
}
