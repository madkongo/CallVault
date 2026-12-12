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

/** G04-C (#143, N2-123): the switch is kept on between failed launch attempts only while it is ours, the recorder is down, recording is on and Wi-Fi is up. */
class RecoveryReleaseHoldTest {

    private val recovering = RecoveryReleaseHold.Situation(
        builtInMode = true, recorderUp = false, recordingOn = true, ownOnSwitch = true, wifi = WifiState.CONNECTED,
    )

    @Test
    fun `no release after a failed attempt while ours and recovering`() {
        assertTrue(RecoveryReleaseHold.holds(recovering))
    }

    @Test
    fun `the recorder coming up releases`() {
        assertFalse(RecoveryReleaseHold.holds(recovering.copy(recorderUp = true)))
    }

    @Test
    fun `recording switched off releases`() {
        assertFalse(RecoveryReleaseHold.holds(recovering.copy(recordingOn = false)))
    }

    @Test
    fun `a mode change to Shizuku releases`() {
        assertFalse(RecoveryReleaseHold.holds(recovering.copy(builtInMode = false)))
    }

    @Test
    fun `Wi-Fi lost or unknown releases`() {
        assertFalse(RecoveryReleaseHold.holds(recovering.copy(wifi = WifiState.NOT_CONNECTED)))
        assertFalse("an unknown Wi-Fi is not a positive reading", RecoveryReleaseHold.holds(recovering.copy(wifi = WifiState.UNKNOWN)))
    }

    @Test
    fun `a switch that is not ours is never held`() {
        assertFalse(RecoveryReleaseHold.holds(recovering.copy(ownOnSwitch = false)))
    }

    @Test
    fun `exactly one situation holds out of every combination`() {
        var holding = 0
        for (b in listOf(true, false)) for (up in listOf(true, false)) for (rec in listOf(true, false)) for (own in listOf(true, false)) for (w in WifiState.entries) {
            if (RecoveryReleaseHold.holds(RecoveryReleaseHold.Situation(b, up, rec, own, w))) holding++
        }
        assertEquals(1, holding)
    }
}
