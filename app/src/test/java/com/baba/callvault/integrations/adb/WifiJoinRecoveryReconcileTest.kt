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

    // ---- review of the port: when the toggle may fire (H1), the marker (H2), the user's setting (M1) ----

    private fun decideFull(
        p: WifiJoinRecoveryPolicy,
        join: Long,
        endedNoService: Boolean = true,
        neverTurnOff: Boolean = false,
    ) = p.decide(
        join = join, recorderAlive = false, wifiConnected = true, wirelessDebuggingOn = true,
        wirelessDebuggingOffByUser = false, hasGrant = true, loopbackArmed = false,
        relaunchEndedNoService = endedNoService, neverTurnOff = neverTurnOff,
    )

    @Test
    fun `no join since the service started means no toggle`() {
        val p = WifiJoinRecoveryPolicy()
        assertEquals(0L, p.current())
        assertEquals(Decision.NO_JOIN, decideFull(p, p.current()))
    }

    @Test
    fun `only a relaunch that ended with no connect service may be followed by the toggle`() {
        val p = WifiJoinRecoveryPolicy()
        assertEquals(Decision.CAUSE_NOT_NO_SERVICE, decideFull(p, p.onJoin(), endedNoService = false))
    }

    @Test
    fun `a relaunch that began before a newer join does not toggle for it`() {
        val p = WifiJoinRecoveryPolicy()
        val startedAt = p.onJoin()
        p.onJoin()
        assertEquals(Decision.SUPERSEDED, decideFull(p, startedAt))
    }

    @Test
    fun `the setting never to turn Wireless debugging off blocks the toggle`() {
        val p = WifiJoinRecoveryPolicy()
        assertEquals(Decision.NEVER_TURN_OFF, decideFull(p, p.onJoin(), neverTurnOff = true))
    }

    @Test
    fun `a marker found at start with the switch still off is switched back on and ownership restored`() {
        assertEquals(JoinToggleRecovery.Action.SWITCH_ON_AND_RESTORE, JoinToggleRecovery.decide(true, 0, userTurnedOff = false))
    }

    @Test
    fun `a marker is never used to switch on what the user turned off since`() {
        assertEquals(JoinToggleRecovery.Action.RESTORE_ONLY, JoinToggleRecovery.decide(true, 0, userTurnedOff = true))
    }

    @Test
    fun `a marker with the switch on or unreadable only restores ownership`() {
        assertEquals(JoinToggleRecovery.Action.RESTORE_ONLY, JoinToggleRecovery.decide(true, 1, false))
        assertEquals(JoinToggleRecovery.Action.RESTORE_ONLY, JoinToggleRecovery.decide(true, null, false))
        assertEquals(JoinToggleRecovery.Action.NOTHING, JoinToggleRecovery.decide(false, 0, false))
    }

    // ---- round 2: the marker has an age (HIGH), Shizuku mode resolves it, the cause is this relaunch's own ----

    private val fresh = 30_000L
    private val stale = JoinToggleRecovery.MAX_FRESH_MS + 1

    @Test
    fun `a stale marker never switches Wireless debugging on, even with the switch reading off`() {
        assertEquals(JoinToggleRecovery.Action.RESTORE_ONLY, JoinToggleRecovery.decide(true, 0, userTurnedOff = false, ageMs = stale))
    }

    @Test
    fun `a marker younger than the limit is still repaired`() {
        assertEquals(JoinToggleRecovery.Action.SWITCH_ON_AND_RESTORE, JoinToggleRecovery.decide(true, 0, false, ageMs = fresh))
        assertEquals(JoinToggleRecovery.Action.SWITCH_ON_AND_RESTORE, JoinToggleRecovery.decide(true, 0, false, ageMs = JoinToggleRecovery.MAX_FRESH_MS))
    }

    @Test
    fun `a marker from the future or of unknown age is stale`() {
        assertEquals(JoinToggleRecovery.Action.RESTORE_ONLY, JoinToggleRecovery.decide(true, 0, false, ageMs = -1L))
        assertEquals(JoinToggleRecovery.Action.RESTORE_ONLY, JoinToggleRecovery.decide(true, 0, false, ageMs = null))
    }

    @Test
    fun `in a mode that is not the built-in one a fresh marker waits and a stale one resolves without writing`() {
        assertEquals(JoinToggleRecovery.Action.WAIT, JoinToggleRecovery.decide(true, 0, false, ageMs = fresh, adbMode = false))
        assertEquals(JoinToggleRecovery.Action.RESTORE_ONLY, JoinToggleRecovery.decide(true, 0, false, ageMs = stale, adbMode = false))
    }

    @Test
    fun `a marker whose prior was not ours makes the switch the user's`() {
        assertTrue(JoinToggleMarker.treatsAsUsers(pending = true, priorEnabledByUs = false))
        assertFalse(JoinToggleMarker.treatsAsUsers(pending = true, priorEnabledByUs = true))
        assertFalse(JoinToggleMarker.treatsAsUsers(pending = false, priorEnabledByUs = false))
    }

    @Test
    fun `begin keeps the prior of a marker that is still pending`() {
        assertEquals(false, JoinToggleMarker.priorToStore(alreadyPending = true, storedPrior = false, currentOurs = true))
        assertEquals(true, JoinToggleMarker.priorToStore(alreadyPending = false, storedPrior = false, currentOurs = true))
    }

    @Test
    fun `the toggle step runs only for a failed launch, not a timed-out one`() {
        assertTrue(WifiJoinRecoveryPolicy.mayToggleAfterLaunch(failed = true, timedOut = false))
        assertFalse(WifiJoinRecoveryPolicy.mayToggleAfterLaunch(failed = false, timedOut = true))
    }

    @Test
    fun `when Android hides the switch the journal says so instead of promising a relaunch switch-on`() {
        assertEquals(
            "Wireless debugging unreadable (Android hides it); toggle not used",
            WifiJoinRecoveryPolicy.Decision.WD_UNREADABLE.reason,
        )
    }
}
