/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.data.PrivilegedMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #413 / GH #89: an answering Shizuku server vetoes the revival in EVERY mode (a live user server must not be killed);
 * what changed is that the log now says which server answered, in which mode.
 * These go through [AdbdRevivalWiring], the code AdbShell calls with its real reads, not through the bare policy.
 */
class ShizukuVetoWiringTest {

    private val stuck = AdbdStoppedStreak(checks = 3, stoppedForMs = AdbdRevivalPolicy.STUCK_AFTER_MS * 3)
    private val firstLook = AdbdStoppedStreak(checks = 1, stoppedForMs = 0)
    private val shell = ShizukuProbe(answers = true, identity = "uid=2000 version=13")
    private val none = ShizukuProbe(answers = false, identity = "no server")

    private fun reads(
        mode: PrivilegedMode = PrivilegedMode.STANDALONE,
        shizuku: ShizukuProbe = shell,
        usbOn: Boolean = true,
        wdOn: Boolean = true,
        streak: AdbdStoppedStreak = stuck,
        callerMayEnable: Boolean = true,
    ) = RevivalReads(
        adbdRaw = "stopped", usbOn = usbOn, usbSource = "setting=1", wirelessDebuggingOn = wdOn, wifi = WifiState.CONNECTED,
        hasGrant = true, callerMayEnable = callerMayEnable, userTurnedWirelessDebuggingOff = false,
        shizuku = shizuku, mode = mode, streak = streak,
    )

    @Test
    fun `standalone keeps the veto even when adbd has stayed stopped, and says which server answered`() {
        val v = AdbdRevivalWiring.decide(reads())
        assertEquals(AdbdRevival.NOTHING, v.decision.revival)
        assertEquals(AdbdRevivalReason.SHIZUKU_SERVER_ANSWERS, v.decision.reason)
        assertTrue(v.inputs, v.inputs.contains("uid=2000 version=13"))
    }

    @Test
    fun `standalone with usb off keeps the veto too`() {
        assertEquals(AdbdRevival.NOTHING, AdbdRevivalWiring.decide(reads(usbOn = false)).decision.revival)
    }

    @Test
    fun `standalone keeps the veto on a first sighting`() {
        val v = AdbdRevivalWiring.decide(reads(streak = firstLook))
        assertEquals(AdbdRevival.NOTHING, v.decision.revival)
        assertEquals(AdbdRevivalReason.SHIZUKU_SERVER_ANSWERS, v.decision.reason)
    }

    @Test
    fun `Shizuku mode keeps the veto whatever the streak`() {
        val v = AdbdRevivalWiring.decide(reads(mode = PrivilegedMode.SHIZUKU, callerMayEnable = false))
        assertEquals(AdbdRevival.NOTHING, v.decision.revival)
        assertEquals(AdbdRevivalReason.SHIZUKU_SERVER_ANSWERS, v.decision.reason)
    }

    @Test
    fun `no Shizuku binder means the usual cycle`() {
        val v = AdbdRevivalWiring.decide(reads(shizuku = none))
        assertEquals(AdbdRevival.CYCLE_WIRELESS_DEBUGGING, v.decision.revival)
    }

    @Test
    fun `the log line names the mode, the answering server and the branch`() {
        val line = AdbdRevivalWiring.decide(reads()).inputs
        assertTrue(line, line.contains("mode=STANDALONE"))
        assertTrue(line, line.contains("shizukuRunning=true (uid=2000 version=13)"))
        assertTrue(line, line.contains("reason="))
    }
}
