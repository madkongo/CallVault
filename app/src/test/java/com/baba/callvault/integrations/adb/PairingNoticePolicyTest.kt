/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #496 (design E2 §1.8, coordinator round 1b): the warning layer. Told once per cycle, in the last 24 h, for a cause the user can fix. */
class PairingNoticePolicyTest {
    private val hour = PairingRefreshPolicy.HOUR_MS
    private fun tell(v: Verdict, remaining: Long = 20 * hour, hopFailed: Boolean = false, toldFor: Long = 0L, last: Long? = 5L) =
        PairingNoticePolicy.decide(v, hopFailed, remaining, toldFor, last)

    @Test
    fun everyCauseTheUserCanFixIsToldInTheLastDay() {
        for (v in listOf(Verdict.GATE, Verdict.NOT_OUR_ON, Verdict.HIDDEN, Verdict.BLOCKED, Verdict.HOP_INEFFECTIVE, Verdict.TOO_CLOSE, Verdict.KEEP_PAIRED_FIRST)) {
            assertTrue("$v", tell(v))
        }
    }

    @Test
    fun aRefreshThatRanAndFailedIsToldToo() = assertTrue(tell(Verdict.RUN, hopFailed = true))

    @Test
    fun aHopThatIsStillOnItsWayIsNotAWarning() {
        assertFalse(tell(Verdict.RUN))
        assertFalse(tell(Verdict.NOT_DUE))
        assertFalse(tell(Verdict.CALL))
        assertFalse(tell(Verdict.BACKING_OFF))
    }

    @Test
    fun noWifiIsToldOnlyInTheLastTwelveHours() {
        assertFalse(tell(Verdict.NETWORK, remaining = 13 * hour))
        assertTrue(tell(Verdict.NETWORK, remaining = 12 * hour))
    }

    @Test
    fun nothingIsToldBeforeTheLastDayOrAfterTheLoss() {
        assertFalse(tell(Verdict.GATE, remaining = 25 * hour))
        assertFalse(tell(Verdict.GATE, remaining = 0L))
        assertFalse(tell(Verdict.GATE, remaining = -hour))
    }

    @Test
    fun theVerdictsThatNeedNoWarningAreNeverTold() {
        for (v in listOf(Verdict.NOT_THIS_MODE, Verdict.OFFLINE_RECORDING, Verdict.LIMIT_OFF, Verdict.ALREADY_LOST, Verdict.LIMIT_TOO_SHORT)) {
            assertFalse("$v", tell(v))
        }
    }

    @Test
    fun onceForTheSameCycleAndAgainForTheNext() {
        assertFalse(tell(Verdict.GATE, toldFor = 5L, last = 5L))
        assertTrue(tell(Verdict.GATE, toldFor = 5L, last = 9L))
    }

    @Test
    fun withNoKnownPairingTimeNothingCanBeSaid() = assertFalse(tell(Verdict.GATE, last = null))
}
