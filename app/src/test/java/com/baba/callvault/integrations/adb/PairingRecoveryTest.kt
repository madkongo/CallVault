/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #496 (coordinator, round 1b): after a failed relaunch the refresh asks the keep-alive service for its own recovery, once, only where the mode
 * allows a relaunch. Between calls "recorder down" is normal in this mode, so a stronger action would break the mode's rule: it stands down and says so.
 */
class PairingRecoveryTest {
    private fun go(verdict: DuringCallsWdPolicy.Relaunch): Triple<PairingRecovery.Action, Int, List<String>> {
        var started = 0
        val said = mutableListOf<String>()
        val action = PairingRecovery.run(verdict, { started++ }, { said += it.render() })
        return Triple(action, started, said)
    }

    @Test
    fun whereTheModeAllowsARelaunchTheKeepAliveIsStartedOnceAndSaid() {
        val (action, started, said) = go(DuringCallsWdPolicy.Relaunch.PROCEED)
        assertEquals(PairingRecovery.Action.ASKED, action)
        assertEquals(1, started)
        assertTrue(said.single().contains("keep-alive"))
    }

    @Test
    fun betweenCallsInTheModeItStandsDownAndSaysWhy() {
        val (action, started, said) = go(DuringCallsWdPolicy.Relaunch.STAND_DOWN)
        assertEquals(PairingRecovery.Action.STOOD_DOWN, action)
        assertEquals(0, started)
        assertTrue(said.single().contains("stand"))
    }

    @Test
    fun anotherModeLeavesTheRecoveryToTheOrdinaryKeepAliveAndAsksNothing() {
        val (action, started, _) = go(DuringCallsWdPolicy.Relaunch.NOT_THIS_MODE)
        assertEquals(PairingRecovery.Action.STOOD_DOWN, action)
        assertEquals(0, started)
    }

    @Test
    fun aStartThatThrowsIsSaidNeverThrown() {
        val said = mutableListOf<String>()
        val action = PairingRecovery.run(DuringCallsWdPolicy.Relaunch.PROCEED, { error("boom") }, { said += it.render() })
        assertEquals(PairingRecovery.Action.STOOD_DOWN, action)
        assertTrue(said.any { it.contains("failure") })
    }
}
