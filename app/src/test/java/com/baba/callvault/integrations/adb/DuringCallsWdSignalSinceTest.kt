/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #496 (L3 of the design): the call signal counter the hop's veto reads, memory only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuringCallsWdSignalSinceTest {
    @Test
    fun noSignalSinceTheTokenIsFalseAndASignalMakesItTrue() {
        DuringCallsWd.forgetForTest()
        val token = DuringCallsWd.signalToken()
        assertFalse(DuringCallsWd.signalSince(token))
        DuringCallsWd.onCallSignal(nowElapsed = 1_000L)
        assertTrue(DuringCallsWd.signalSince(token))
        DuringCallsWd.forgetForTest()
    }

    @Test
    fun aNewTokenIsClearAgain() {
        DuringCallsWd.forgetForTest()
        DuringCallsWd.onCallSignal(nowElapsed = 1_000L)
        val token = DuringCallsWd.signalToken()
        assertFalse(DuringCallsWd.signalSince(token))
        DuringCallsWd.forgetForTest()
    }

    @Test
    fun theOwnEnableAllowanceLiftsTheIdleBlockOnlyInsideTheBlock() {
        DuringCallsWd.forgetForTest()
        var inside: Boolean? = null
        DuringCallsWd.whileOwnEnableAllowed { inside = DuringCallsWd.ownEnableAllowedNow() }
        assertEquals(true, inside)
        assertFalse("restored after the block", DuringCallsWd.ownEnableAllowedNow())
        DuringCallsWd.forgetForTest()
    }

    @Test
    fun theOwnEnableAllowanceIsRestoredAfterAThrow() {
        DuringCallsWd.forgetForTest()
        runCatching { DuringCallsWd.whileOwnEnableAllowed { error("boom") } }
        assertFalse(DuringCallsWd.ownEnableAllowedNow())
        DuringCallsWd.forgetForTest()
    }
}
