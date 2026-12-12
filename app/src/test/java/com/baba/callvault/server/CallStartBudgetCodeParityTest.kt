/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #484, R1 round 2: the typed `endReasonCode()` and the String `endReason()` agree for every combination of what can end a start. */
class CallStartBudgetCodeParityTest {

    private fun words(c: CallStartBudget.EndReasonCode?): String? = when (c) {
        null -> null
        CallStartBudget.EndReasonCode.STOP -> "a STOP arrived"
        CallStartBudget.EndReasonCode.NEW_CALL -> "a new call was announced"
        CallStartBudget.EndReasonCode.NEWER_START -> "a newer START was accepted"
        CallStartBudget.EndReasonCode.SWITCHED_OFF -> "recording was switched off"
    }

    @Test
    fun `both forms agree for every combination of stop, newer start, announced call and switched off`() {
        for (mask in 0 until 16) {
            var off = false
            val serials = CallStartSerials { off }
            val budget = serials.onAcceptedStart(0L)
            if (mask and 1 != 0) serials.onStop()
            if (mask and 2 != 0) serials.onAcceptedStart(1L)
            if (mask and 4 != 0) serials.onNewCallAnnounced()
            if (mask and 8 != 0) off = true
            assertEquals("mask $mask", budget.endReason(), words(budget.endReasonCode()))
        }
    }
}
