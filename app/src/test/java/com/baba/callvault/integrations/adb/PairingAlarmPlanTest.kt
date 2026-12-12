/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Trigger
import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #496 (design E2 §1.4): when the alarm is re-armed, and which verdicts end it. */
class PairingAlarmPlanTest {
    private val day = 24 * PairingRefreshPolicy.HOUR_MS
    private val now = 10_000_000_000_000L

    @Test fun theAlarmIsADayBeforeTheLimit() = assertEquals(1_000L + 6 * day, PairingAlarmPlan.dueAt(1_000L, 7 * day))

    @Test
    fun aNotDueVerdictRearmsAtTheDueTime() = assertEquals(now + 2 * day, PairingAlarmPlan.after(Verdict.NOT_DUE, now + 2 * day, now))

    @Test
    fun aVerdictThatMayClearRearmsInAnHour() {
        for (v in listOf(Verdict.CALL, Verdict.GATE, Verdict.NETWORK, Verdict.BLOCKED, Verdict.NOT_OUR_ON, Verdict.HIDDEN, Verdict.BACKING_OFF)) {
            assertEquals("$v", now + PairingAlarmPlan.RETRY_MS, PairingAlarmPlan.after(v, null, now))
        }
    }

    @Test
    fun aTerminalVerdictEndsTheAlarm() {
        for (v in listOf(Verdict.TOO_CLOSE, Verdict.ALREADY_LOST, Verdict.HOP_INEFFECTIVE, Verdict.LIMIT_OFF, Verdict.NOT_THIS_MODE, Verdict.LIMIT_TOO_SHORT, Verdict.KEEP_PAIRED_FIRST)) {
            assertNull("$v", PairingAlarmPlan.after(v, now + day, now))
        }
    }

    @Test
    fun aNotDueVerdictWithNoDueTimeEndsTheAlarmNotRearmsAtZero() = assertNull(PairingAlarmPlan.after(Verdict.NOT_DUE, null, now))

    @Test
    fun aRunVerdictNeverPlansByItself() = assertNull("the hop's outcome plans it", PairingAlarmPlan.after(Verdict.RUN, null, now))
}
