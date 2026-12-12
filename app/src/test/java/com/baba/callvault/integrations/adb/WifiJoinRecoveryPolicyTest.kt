/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.WifiJoinRecoveryPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BabApps item 143: after a Wi-Fi join with the recorder down, Wireless debugging is toggled once per join,
 * and never against the user's choice (reboot-deadlock-wd-off-by-user, only-undo-switches-we-set).
 */
class WifiJoinRecoveryPolicyTest {

    private fun decide(
        policy: WifiJoinRecoveryPolicy,
        join: Long,
        recorderAlive: Boolean = false,
        wifiConnected: Boolean = true,
        wdOn: Boolean = true,
        offByUser: Boolean = false,
        grant: Boolean = true,
        loopbackArmed: Boolean = false,
    ) = policy.decide(join, recorderAlive, wifiConnected, wdOn, offByUser, grant, loopbackArmed)

    @Test
    fun `recorder down, Wi-Fi up, Wireless debugging on - toggle`() {
        val p = WifiJoinRecoveryPolicy()
        assertEquals(Decision.TOGGLE, decide(p, p.onJoin()))
    }

    @Test
    fun `only once per join`() {
        val p = WifiJoinRecoveryPolicy()
        val join = p.onJoin()
        assertEquals(Decision.TOGGLE, decide(p, join))
        p.markToggled(join)
        assertEquals(Decision.ALREADY_TRIED, decide(p, join))
    }

    @Test
    fun `a new join gets its own toggle`() {
        val p = WifiJoinRecoveryPolicy()
        val first = p.onJoin()
        p.markToggled(first)
        val second = p.onJoin()
        assertEquals(Decision.TOGGLE, decide(p, second))
    }

    @Test
    fun `an older join is superseded by a newer one`() {
        val p = WifiJoinRecoveryPolicy()
        val first = p.onJoin()
        p.onJoin()
        assertEquals(Decision.SUPERSEDED, decide(p, first))
    }

    @Test
    fun `never after the user turned Wireless debugging off`() {
        val p = WifiJoinRecoveryPolicy()
        assertEquals(Decision.USER_TURNED_OFF, decide(p, p.onJoin(), offByUser = true))
        // even when the switch happens to read on
        assertEquals(Decision.USER_TURNED_OFF, decide(p, p.onJoin(), offByUser = true, wdOn = true))
    }

    @Test
    fun `a recorder that is up is left alone`() {
        val p = WifiJoinRecoveryPolicy()
        assertEquals(Decision.RECORDER_UP, decide(p, p.onJoin(), recorderAlive = true))
    }

    @Test
    fun `no Wi-Fi any more, no toggle`() {
        val p = WifiJoinRecoveryPolicy()
        assertEquals(Decision.WIFI_GONE, decide(p, p.onJoin(), wifiConnected = false))
    }

    @Test
    fun `a switch that reads off is the normal relaunch's job`() {
        val p = WifiJoinRecoveryPolicy()
        assertEquals(Decision.WD_OFF, decide(p, p.onJoin(), wdOn = false))
    }

    @Test
    fun `no grant, no toggle`() {
        val p = WifiJoinRecoveryPolicy()
        assertEquals(Decision.NO_GRANT, decide(p, p.onJoin(), grant = false))
    }

    @Test
    fun `an armed off-Wi-Fi listener means the keep-alive does not need Wireless debugging`() {
        val p = WifiJoinRecoveryPolicy()
        assertEquals(Decision.LOOPBACK_ARMED, decide(p, p.onJoin(), loopbackArmed = true))
    }

    @Test
    fun `every decision has a reason for the journal`() {
        Decision.values().forEach { assert(it.reason.isNotBlank()) }
    }
}
