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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps item 143 ported onto 2.5.2: the join toggle must respect what 2.5.2 decided since (the typed refusal that stands
 * until the network changes, the mode and call guards of the relaunch), and the no-service back-off must not fight the
 * refusal latch (one rule per cause).
 */
class WifiJoinRecoveryReconcileTest {

    private fun decide(
        p: WifiJoinRecoveryPolicy,
        join: Long,
        adbMode: Boolean = true,
        callInProgress: Boolean = false,
        refusalStands: Boolean = false,
    ) = p.decide(
        join = join, recorderAlive = false, wifiConnected = true, wirelessDebuggingOn = true,
        wirelessDebuggingOffByUser = false, hasGrant = true, loopbackArmed = false,
        adbMode = adbMode, callInProgress = callInProgress, refusalStands = refusalStands,
    )

    @Test
    fun `a refusal that still stands on this network blocks the toggle`() {
        val p = WifiJoinRecoveryPolicy()
        assertEquals(Decision.REFUSAL_STANDS, decide(p, p.onJoin(), refusalStands = true))
    }

    @Test
    fun `a refused toggle is not counted as used when nothing was written`() {
        val p = WifiJoinRecoveryPolicy()
        val join = p.onJoin()
        assertEquals(Decision.REFUSAL_STANDS, decide(p, join, refusalStands = true))
        // The refusal ended (the network changed, same join id): the toggle is still available.
        assertEquals(Decision.TOGGLE, decide(p, join, refusalStands = false))
    }

    @Test
    fun `Shizuku mode never toggles Wireless debugging`() {
        val p = WifiJoinRecoveryPolicy()
        assertEquals(Decision.NOT_ADB_MODE, decide(p, p.onJoin(), adbMode = false))
    }

    @Test
    fun `a call in progress blocks the toggle`() {
        val p = WifiJoinRecoveryPolicy()
        assertEquals(Decision.CALL_IN_PROGRESS, decide(p, p.onJoin(), callInProgress = true))
    }

    @Test
    fun `only a no-service answer feeds the retry back-off, the refusal has its own latch`() {
        assertTrue(ConnectServiceBackoff.feedsBackoff(AdbShell.BaseConnect.NO_ADB_SERVICE))
        assertFalse(ConnectServiceBackoff.feedsBackoff(AdbShell.BaseConnect.WIRELESS_DEBUGGING_REFUSED))
        assertFalse(ConnectServiceBackoff.feedsBackoff(AdbShell.BaseConnect.NO_WIFI))
        assertFalse(ConnectServiceBackoff.feedsBackoff(AdbShell.BaseConnect.CONNECT_LOCK_BUSY))
        assertFalse(ConnectServiceBackoff.feedsBackoff(AdbShell.BaseConnect.PAIRING_REQUIRED))
    }
}
