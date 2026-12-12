/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BabApps #124 (design W1-G04 §7, 8.1 DuringCallsWdPolicyTest): the state table of "Wireless debugging only during calls". */
class DuringCallsWdPolicyTest {
    private val arm = DuringCallsWdPolicy.ArmInputs(
        modeActive = true, wish = UserWdWish.NONE, autoBlocked = false, writeState = AppWriteState.WORKS,
        wifi = WifiState.CONNECTED, trust = DuringCallsWdPolicy.Trust.TRUSTED, wdNow = WdState.OFF,
    )

    @Test fun `a trusted Wi-Fi with the switch off arms`() = assertNull(DuringCallsWdPolicy.armBlock(arm))

    @Test fun `the mode not chosen never arms`() =
        assertEquals(DuringCallsWdPolicy.ArmBlock.NOT_THIS_MODE, DuringCallsWdPolicy.armBlock(arm.copy(modeActive = false)))

    @Test fun `the user's off or an open question about it is never overridden`() {
        assertEquals(DuringCallsWdPolicy.ArmBlock.WISH_OFF, DuringCallsWdPolicy.armBlock(arm.copy(wish = UserWdWish.WANTS_OFF)))
        assertEquals(DuringCallsWdPolicy.ArmBlock.ASKING, DuringCallsWdPolicy.armBlock(arm.copy(wish = UserWdWish.ASKING)))
    }

    @Test fun `Auto Blocker blocks it, a blocked writer blocks it`() {
        assertEquals(DuringCallsWdPolicy.ArmBlock.AUTO_BLOCKER, DuringCallsWdPolicy.armBlock(arm.copy(autoBlocked = true)))
        assertEquals(DuringCallsWdPolicy.ArmBlock.WRITER_BLOCKED, DuringCallsWdPolicy.armBlock(arm.copy(writeState = AppWriteState.BLOCKED)))
    }

    @Test fun `no Wi-Fi blocks it and an unreadable Wi-Fi is no permission`() {
        assertEquals(DuringCallsWdPolicy.ArmBlock.NO_WIFI, DuringCallsWdPolicy.armBlock(arm.copy(wifi = WifiState.NOT_CONNECTED)))
        assertEquals(DuringCallsWdPolicy.ArmBlock.WIFI_UNKNOWN, DuringCallsWdPolicy.armBlock(arm.copy(wifi = WifiState.UNKNOWN)))
    }

    @Test fun `a network that refused or was never checked does not arm, so a call never meets Android's prompt`() {
        assertEquals(DuringCallsWdPolicy.ArmBlock.NETWORK_REFUSED, DuringCallsWdPolicy.armBlock(arm.copy(trust = DuringCallsWdPolicy.Trust.REFUSED)))
        assertEquals(DuringCallsWdPolicy.ArmBlock.NETWORK_NOT_PROBED, DuringCallsWdPolicy.armBlock(arm.copy(trust = DuringCallsWdPolicy.Trust.NEVER_PROBED)))
    }

    @Test fun `a switch that already reads on needs no network judgement and no write`() {
        val unknownNetwork = arm.copy(wdNow = WdState.ON, trust = DuringCallsWdPolicy.Trust.NEVER_PROBED, wifi = WifiState.UNKNOWN)
        assertNull(DuringCallsWdPolicy.armBlock(unknownNetwork))
    }

    @Test fun `even an on switch never arms against the user's off`() =
        assertEquals(DuringCallsWdPolicy.ArmBlock.WISH_OFF, DuringCallsWdPolicy.armBlock(arm.copy(wdNow = WdState.ON, wish = UserWdWish.WANTS_OFF)))

    @Test fun `unreadable switch state is treated as off for arming, not as on`() {
        assertEquals(DuringCallsWdPolicy.ArmBlock.NETWORK_NOT_PROBED, DuringCallsWdPolicy.armBlock(arm.copy(wdNow = WdState.UNKNOWN, trust = DuringCallsWdPolicy.Trust.NEVER_PROBED)))
        assertEquals(DuringCallsWdPolicy.ArmBlock.NETWORK_NOT_PROBED, DuringCallsWdPolicy.armBlock(arm.copy(wdNow = WdState.NO_INFO, trust = DuringCallsWdPolicy.Trust.NEVER_PROBED)))
    }

    @Test fun `the keep-alive stands down between calls and proceeds only while a call is up`() {
        assertEquals(DuringCallsWdPolicy.Relaunch.NOT_THIS_MODE, DuringCallsWdPolicy.relaunch(modeActive = false, callUp = true))
        assertEquals(DuringCallsWdPolicy.Relaunch.STAND_DOWN, DuringCallsWdPolicy.relaunch(modeActive = true, callUp = false))
        assertEquals(DuringCallsWdPolicy.Relaunch.STAND_DOWN, DuringCallsWdPolicy.relaunch(modeActive = true, callUp = null))
        assertEquals(DuringCallsWdPolicy.Relaunch.PROCEED, DuringCallsWdPolicy.relaunch(modeActive = true, callUp = true))
    }

    @Test fun `an open arm window lets the relaunch proceed with no call up, and no window stands down`() {
        // A VoIP ring (telephony idle, audio normal) and a dial (before OFFHOOK) have callUp false, yet the arming they asked for needs the recorder.
        assertEquals(DuringCallsWdPolicy.Relaunch.PROCEED, DuringCallsWdPolicy.relaunch(modeActive = true, callUp = false, armWindowOpen = true))
        assertEquals(DuringCallsWdPolicy.Relaunch.PROCEED, DuringCallsWdPolicy.relaunch(modeActive = true, callUp = null, armWindowOpen = true))
        assertEquals(DuringCallsWdPolicy.Relaunch.STAND_DOWN, DuringCallsWdPolicy.relaunch(modeActive = true, callUp = false, armWindowOpen = false))
        assertEquals(DuringCallsWdPolicy.Relaunch.NOT_THIS_MODE, DuringCallsWdPolicy.relaunch(modeActive = false, callUp = false, armWindowOpen = true))
    }

    private fun hold(
        mode: Boolean = true, waiting: Boolean = true, callUp: Boolean? = false, recording: Boolean? = false,
        idle: Long = DuringCallsWdPolicy.RELEASE_IDLE_MS,
    ) = DuringCallsWdPolicy.releaseHold(mode, waiting, callUp, recording, idle)

    @Test fun `the release runs only when idle for 30 s with no call and no recording`() {
        assertNull(hold())
        assertEquals(DuringCallsWdPolicy.ReleaseHold.TOO_SOON, hold(idle = DuringCallsWdPolicy.RELEASE_IDLE_MS - 1))
        assertEquals(DuringCallsWdPolicy.ReleaseHold.CALL_UP, hold(callUp = true))
        assertEquals(DuringCallsWdPolicy.ReleaseHold.RECORDING, hold(recording = true))
    }

    @Test fun `an unreadable call or recording state holds the release`() {
        assertEquals(DuringCallsWdPolicy.ReleaseHold.CALL_UNKNOWN, hold(callUp = null))
        assertEquals(DuringCallsWdPolicy.ReleaseHold.RECORDING_UNKNOWN, hold(recording = null))
    }

    @Test fun `nothing is released that is not waiting or when the mode is off`() {
        assertEquals(DuringCallsWdPolicy.ReleaseHold.NOT_WAITING, hold(waiting = false))
        assertEquals(DuringCallsWdPolicy.ReleaseHold.NOT_THIS_MODE, hold(mode = false))
    }

    private fun skip(
        mode: Boolean = true, callUp: Boolean? = false, wifi: WifiState = WifiState.CONNECTED,
        trust: DuringCallsWdPolicy.Trust = DuringCallsWdPolicy.Trust.NEVER_PROBED, wd: WdState = WdState.OFF,
        wish: UserWdWish = UserWdWish.NONE, autoBlocked: Boolean = false, write: AppWriteState = AppWriteState.WORKS, reprobe: Boolean = false,
    ) = DuringCallsWdPolicy.probeSkip(mode, callUp, wifi, trust, wd, wish, autoBlocked, write, reprobe)

    @Test fun `a new network is probed with no call up`() = assertNull(skip())

    @Test fun `the probe never runs during a call, or when the call state cannot be read`() {
        assertEquals(DuringCallsWdPolicy.ProbeSkip.CALL_UP, skip(callUp = true))
        assertEquals(DuringCallsWdPolicy.ProbeSkip.CALL_UNKNOWN, skip(callUp = null))
    }

    @Test fun `a trusted network is not probed again, a refused one only after six hours`() {
        assertEquals(DuringCallsWdPolicy.ProbeSkip.ALREADY_JUDGED, skip(trust = DuringCallsWdPolicy.Trust.TRUSTED))
        assertEquals(DuringCallsWdPolicy.ProbeSkip.REFUSED_RECENTLY, skip(trust = DuringCallsWdPolicy.Trust.REFUSED))
        assertNull(skip(trust = DuringCallsWdPolicy.Trust.REFUSED, reprobe = true))
    }

    @Test fun `a switch that is already on, the user's off, a blocker or a blocked writer is never probed`() {
        assertEquals(DuringCallsWdPolicy.ProbeSkip.WD_ALREADY_ON, skip(wd = WdState.ON))
        assertEquals(DuringCallsWdPolicy.ProbeSkip.WISH_OFF, skip(wish = UserWdWish.WANTS_OFF))
        assertEquals(DuringCallsWdPolicy.ProbeSkip.ASKING, skip(wish = UserWdWish.ASKING))
        assertEquals(DuringCallsWdPolicy.ProbeSkip.AUTO_BLOCKER, skip(autoBlocked = true))
        assertEquals(DuringCallsWdPolicy.ProbeSkip.WRITER_BLOCKED, skip(write = AppWriteState.BLOCKED))
        assertEquals(DuringCallsWdPolicy.ProbeSkip.NO_WIFI, skip(wifi = WifiState.UNKNOWN))
    }

    @Test fun `the read-back judges the network only on a real answer`() {
        assertEquals(DuringCallsWdPolicy.ProbeVerdict.TRUSTED, DuringCallsWdPolicy.probeVerdict(WdState.ON))
        assertEquals(DuringCallsWdPolicy.ProbeVerdict.REFUSED, DuringCallsWdPolicy.probeVerdict(WdState.OFF))
        assertEquals(DuringCallsWdPolicy.ProbeVerdict.UNKNOWN, DuringCallsWdPolicy.probeVerdict(WdState.UNKNOWN))
        assertEquals(DuringCallsWdPolicy.ProbeVerdict.UNKNOWN, DuringCallsWdPolicy.probeVerdict(WdState.NO_INFO))
    }

    @Test fun `the choice is offered where the app can write, and a learned refusal says why not (#407)`() {
        assertEquals(DuringCallsWdPolicy.Availability.Available, DuringCallsWdPolicy.choiceAvailability(builtIn = true, writeState = AppWriteState.WORKS))
        assertEquals(DuringCallsWdPolicy.Availability.Available, DuringCallsWdPolicy.choiceAvailability(builtIn = true, writeState = AppWriteState.UNKNOWN))
        assertEquals(
            DuringCallsWdPolicy.Availability.Unavailable(DuringCallsWdPolicy.Reason.WRITER_BLOCKED),
            DuringCallsWdPolicy.choiceAvailability(builtIn = true, writeState = AppWriteState.BLOCKED),
        )
        assertEquals(
            DuringCallsWdPolicy.Availability.Unavailable(DuringCallsWdPolicy.Reason.NOT_BUILT_IN),
            DuringCallsWdPolicy.choiceAvailability(builtIn = false, writeState = AppWriteState.WORKS),
        )
    }
}
