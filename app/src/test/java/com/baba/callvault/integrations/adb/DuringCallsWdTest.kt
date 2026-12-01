/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.testing.SharedStateReset
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #124 (design W1-G04 §7): the mode's run-time reads and the one gate through real wiring: the stored flag, the learned refusal (#407),
 * the ring/dial window, and the enable gate every writer passes. Nothing here uses the phone's switches.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuringCallsWdTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)

    @Before fun setUp() { SharedStateReset.resetAll() }
    @After fun tearDown() { SharedStateReset.resetAll() }

    private fun choose() = WirelessDebuggingModeStore.apply(prefs, WirelessDebuggingMode.DURING_CALLS)

    @Test fun `a user who never chose it sees no change`() {
        assertFalse(DuringCallsWd.isActive(context))
        assertFalse(DuringCallsWd.idleBlocksEnable(context))
        assertEquals(DuringCallsWdPolicy.Relaunch.NOT_THIS_MODE, DuringCallsWd.relaunchVerdict(context))
    }

    @Test fun `choosing it stores three keys and reading them back gives the same choice`() {
        choose()
        assertEquals(WirelessDebuggingMode.DURING_CALLS, WirelessDebuggingModeStore.current(prefs))
        assertFalse(prefs.isWirelessDebuggingEnforced())
        assertFalse(prefs.isWirelessDebuggingNeverTurnOff())
        assertTrue(prefs.isWirelessDebuggingDuringCalls())
    }

    @Test fun `any later choice clears the during-calls flag`() {
        choose()
        WirelessDebuggingModeStore.apply(prefs, WirelessDebuggingMode.KEEP_ON)
        assertFalse(prefs.isWirelessDebuggingDuringCalls())
        assertEquals(WirelessDebuggingMode.KEEP_ON, WirelessDebuggingModeStore.current(prefs))
    }

    @Test fun `chosen and idle, every writer is kept from switching it on`() {
        choose()
        assertTrue(DuringCallsWd.isActive(context))
        assertTrue(DuringCallsWd.idleBlocksEnable(context, nowElapsed = 1_000L))
        assertEquals(DuringCallsWdPolicy.Relaunch.STAND_DOWN, DuringCallsWd.relaunchVerdict(context))
    }

    @Test fun `a dial or an app call ring with no call up yet lets the recorder relaunch while the window is open, and not before or after`() {
        choose()
        assertEquals("no signal: between calls the keep-alive stands down", DuringCallsWdPolicy.Relaunch.STAND_DOWN, DuringCallsWd.relaunchVerdict(context, nowElapsed = 10_000L))
        DuringCallsWd.onCallSignal(nowElapsed = 10_000L)
        assertEquals(DuringCallsWdPolicy.Relaunch.PROCEED, DuringCallsWd.relaunchVerdict(context, nowElapsed = 10_001L))
        assertEquals(DuringCallsWdPolicy.Relaunch.STAND_DOWN, DuringCallsWd.relaunchVerdict(context, nowElapsed = 10_000L + DuringCallsWdPolicy.ARM_WINDOW_MS))
    }

    @Test fun `a call that went idle closes the window, so a recorder death in the quiet time does not switch the switch back on`() {
        choose()
        DuringCallsWd.onCallSignal(nowElapsed = 10_000L)
        assertEquals(DuringCallsWdPolicy.Relaunch.PROCEED, DuringCallsWd.relaunchVerdict(context, nowElapsed = 10_500L))
        DuringCallsWd.onCallIdle(nowElapsed = 11_000L)
        assertEquals(DuringCallsWdPolicy.Relaunch.STAND_DOWN, DuringCallsWd.relaunchVerdict(context, nowElapsed = 12_000L))
        assertTrue(DuringCallsWd.idleBlocksEnable(context, nowElapsed = 12_000L, trust = { DuringCallsWdPolicy.Trust.TRUSTED }))
    }

    @Test fun `a ring the veto blocked opens no window`() {
        choose()
        DuringCallsWd.onCallSignal() // the unit-test phone reads no network identity: the veto blocks
        assertTrue(DuringCallsWd.vetoRing(context))
        assertEquals(DuringCallsWdPolicy.Relaunch.STAND_DOWN, DuringCallsWd.relaunchVerdict(context))
    }

    @Test fun `both app-call end paths tell the mode the call is over`() {
        val detector = java.io.File("src/main/java/com/baba/callvault/services/recording/VoipCallDetector.kt").readText()
        assertTrue(detector.split("DuringCallsWd.onCallIdle()").size - 1 >= 2)
    }

    @Test fun `the recorder-down alert ignores the window, so a ring does not raise it`() {
        choose()
        DuringCallsWd.onCallSignal(nowElapsed = 10_000L)
        assertEquals(DuringCallsWdPolicy.Relaunch.STAND_DOWN, DuringCallsWd.relaunchVerdict(context, nowElapsed = 10_001L, armWindow = false))
    }

    @Test fun `a ring or a dial opens the window for our own switch-on, and it closes again`() {
        choose()
        val trusted = { DuringCallsWdPolicy.Trust.TRUSTED }
        DuringCallsWd.onCallSignal(nowElapsed = 10_000L)
        assertFalse(DuringCallsWd.idleBlocksEnable(context, nowElapsed = 10_000L + DuringCallsWdPolicy.ARM_WINDOW_MS - 1, trust = trusted))
        assertTrue(DuringCallsWd.idleBlocksEnable(context, nowElapsed = 10_000L + DuringCallsWdPolicy.ARM_WINDOW_MS, trust = trusted))
    }

    @Test fun `inside the window a network that never allowed Wireless debugging still blocks, so a call never meets Android's prompt`() {
        choose()
        DuringCallsWd.onCallSignal(nowElapsed = 10_000L)
        for (t in listOf(DuringCallsWdPolicy.Trust.NEVER_PROBED, DuringCallsWdPolicy.Trust.REFUSED)) {
            assertTrue(DuringCallsWd.idleBlocksEnable(context, nowElapsed = 10_001L, trust = { t }))
        }
    }

    @Test fun `a learned refusal of the app's own write turns the mode off, so a stored choice never costs calls (#407)`() {
        choose()
        PrefsAppWriteLatch(context).markBlocked("test")
        assertFalse(DuringCallsWd.isActive(context))
        assertFalse(DuringCallsWd.idleBlocksEnable(context))
        assertEquals(
            DuringCallsWdPolicy.Availability.Unavailable(DuringCallsWdPolicy.Reason.WRITER_BLOCKED),
            DuringCallsWd.availability(context),
        )
    }

    @Test fun `the enable gate keeps the switch off for the revival, the join recovery and the unlock re-apply, but not for a button the user pressed`() {
        val idle = WirelessDebuggingEnableGate.decide(alreadyOn = false, hasGrant = true, wifi = WifiState.CONNECTED, duringCallsIdle = true)
        assertEquals(WirelessDebuggingEnable.DURING_CALLS_IDLE, idle)
        assertEquals(
            WirelessDebuggingEnable.WRITE,
            WirelessDebuggingEnableGate.decide(alreadyOn = false, hasGrant = true, wifi = WifiState.CONNECTED, duringCallsIdle = true, userRequested = true),
        )
        assertEquals(
            WirelessDebuggingEnable.ALREADY_ON,
            WirelessDebuggingEnableGate.decide(alreadyOn = true, hasGrant = true, wifi = WifiState.CONNECTED, duringCallsIdle = true),
        )
        assertEquals(
            WirelessDebuggingEnable.RESPECT_USER,
            WirelessDebuggingEnableGate.decide(alreadyOn = false, hasGrant = true, wifi = WifiState.CONNECTED, userTurnedOff = true, duringCallsIdle = true),
        )
    }

    @Test fun `the unlock re-apply stands down in this mode`() {
        val ok = UnlockReapplyPolicy.Inputs(
            usesAdb = true, wish = UserWdWish.NONE, refusalStands = false, autoBlocked = false, callInProgress = false,
            wifi = WifiState.CONNECTED, wdNow = WdState.OFF, lastIsTheRevert = true,
        )
        assertEquals(null, UnlockReapplyPolicy.blockOf(ok))
        assertEquals(UnlockReapplyPolicy.Block.DURING_CALLS, UnlockReapplyPolicy.blockOf(ok.copy(duringCalls = true)))
    }

    @Test fun `SharedStateReset clears the window, the hook and the said-line`() {
        DuringCallsWd.onCallSignal(nowElapsed = 5L)
        DuringCallsWd.postDelayed = { }
        SharedStateReset.resetAll()
        org.junit.Assert.assertNull(DuringCallsWd.postDelayed)
        choose()
        assertTrue("window closed by the reset", DuringCallsWd.idleBlocksEnable(context, nowElapsed = 6L, trust = { DuringCallsWdPolicy.Trust.TRUSTED }))
    }

    @Test fun `a ring in a phone that never chose the mode is never vetoed`() {
        assertFalse(DuringCallsWd.vetoRing(context))
        assertEquals(DuringCallsWdPolicy.ArmBlock.NOT_THIS_MODE, DuringCallsWd.armBlockNow(context))
    }

    @Test fun `a ring on a network that never allowed Wireless debugging is vetoed, so no switch-on is tried and no Android prompt can appear`() {
        choose()
        // A unit-test phone reads no network identity: the network is never probed, whatever the Wi-Fi reads.
        assertTrue(DuringCallsWd.vetoRing(context))
        val expected = when (WifiState.of(context)) {
            WifiState.NOT_CONNECTED -> DuringCallsWdPolicy.ArmBlock.NO_WIFI
            WifiState.UNKNOWN -> DuringCallsWdPolicy.ArmBlock.WIFI_UNKNOWN
            WifiState.CONNECTED -> DuringCallsWdPolicy.ArmBlock.NETWORK_NOT_PROBED
        }
        assertEquals("blocked before any switch, for the one cause this phone's Wi-Fi reads", expected, DuringCallsWd.armBlockNow(context))
    }

    @Test fun `the user's off is never overridden by a ring`() {
        choose()
        WdLedger.of(context).setWish(UserWdWish.WANTS_OFF, com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.WdLines.DC_ARM_GO))
        assertEquals(DuringCallsWdPolicy.ArmBlock.WISH_OFF, DuringCallsWd.armBlockNow(context))
    }
}
