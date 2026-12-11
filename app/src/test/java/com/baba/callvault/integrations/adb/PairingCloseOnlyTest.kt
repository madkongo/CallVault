/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Trigger
import com.baba.callvault.utils.safelog.SafeLine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #496 (round 3 M2): a worker pass or a join only CLOSES a leftover listener; it never opens one. */
class PairingCloseOnlyTest {
    private class Clock(var mk: HopMarker) : PairingClock {
        var last: Long? = null
        override fun lastKeyAuthWall() = last
        override fun setLastKeyAuth(wall: Long, source: ClockSource) { last = wall }
        override fun source() = null
        override fun marker() = mk
        override fun setMarker(marker: HopMarker) { mk = marker }
        override fun lastTryWall() = 0L
        override fun setLastTryWall(wall: Long) {}
        override fun ineffectiveHops() = 0
        override fun setIneffectiveHops(count: Int) {}
    }

    private class Steps : HopSteps {
        val calls = mutableListOf<String>()
        override fun vetoed() = false
        override fun elapsedMs() = 0L
        override fun nowWall() = 1_000_000L
        override fun bootCount() = 7
        override suspend fun pause(ms: Long) {}
        override fun connectViaWirelessDebugging(): Boolean { calls += "wd"; return true }
        override fun fireTcpip(): FireResult { calls += "fire"; return FireResult.FIRED }
        override fun connectLoopbackOnce(): Boolean { calls += "connect"; return true }
        override fun recorderState(): RecorderState { calls += "recorder"; return RecorderState.ALIVE }
        override fun readTruth(): PairingRead { calls += "read"; return PairingRead.Found(1_000_100L) }
        override fun closeUsb(): CloseResult { calls += "close"; return CloseResult.CLOSED }
        override fun awaitAdbdBack(): Boolean = true
        override fun finishGate() {}
        override fun relaunchRecorder(): Relaunch = Relaunch.Back(1)
        override fun askRecovery() {}
        override fun releaseWirelessDebugging() { calls += "release-wd" }
        override fun say(line: SafeLine) {}
    }

    private class Env(val clock: PairingClock) : RefreshEnv {
        var close = PairingClosePass.Inputs(
            modeActive = true, marker = HopMarker(HopStage.NONE, 7), bootCount = 7, callBusy = false, wifiConnected = true, networkTrusted = true,
            adbdUp = false, gateRefuses = false, blocked = false, wdOnNotOurs = false, lastTryWall = 0L, nowWall = 10_000_000L,
        )
        val said = mutableListOf<String>()
        var rearmed = 0
        override fun inputs(trigger: Trigger, read: PairingRead?): PairingRefreshPolicy.Inputs = error("a close-only pass reads no refresh rules")
        override fun closeInputs() = close.copy(marker = clock.marker())
        override fun readTruth(): PairingRead = error("a close-only pass reads nothing before the close")
        override fun nowWall() = 10_000_000L
        override fun effectiveLimitMs() = 7 * 24 * 3_600_000L
        override fun rearmAt(wall: Long) { rearmed++ }
        override fun cancelAlarm() {}
        override fun say(key: String, line: SafeLine) { said += key }
    }

    private fun go(marker: HopMarker, tweak: (Env) -> Unit = {}): Triple<Steps, Clock, Env> {
        val clock = Clock(marker)
        val env = Env(clock).also(tweak)
        val steps = Steps()
        runBlocking { PairingRefresh.closeOnly(env, steps, clock) }
        return Triple(steps, clock, env)
    }

    @Test
    fun anArmedListenerIsClosedAndNeverReopened() {
        val (steps, clock, _) = go(HopMarker(HopStage.ARM_SENT, 7))
        assertTrue(steps.calls.contains("close"))
        assertFalse(steps.calls.contains("fire"))
        assertEquals(HopStage.NONE, clock.mk.stage)
    }

    @Test
    fun noMarkerMeansNothingAtAll() {
        val (steps, _, env) = go(HopMarker(HopStage.NONE, 7))
        assertTrue(steps.calls.isEmpty())
        assertTrue(env.said.isEmpty())
    }

    @Test
    fun aStaleMarkerOfAnotherBootIsClearedWithoutARestart() {
        val (steps, clock, _) = go(HopMarker(HopStage.ARM_SENT, 6))
        assertEquals(HopStage.NONE, clock.mk.stage)
        assertFalse(steps.calls.contains("close"))
    }

    @Test
    fun anUntrustedNetworkLeavesTheMarkerAndWritesNothing() {
        val (steps, clock, env) = go(HopMarker(HopStage.ARM_SENT, 7)) { it.close = it.close.copy(networkTrusted = false) }
        assertEquals(HopStage.ARM_SENT, clock.mk.stage)
        assertFalse("no Wireless-debugging write on an untrusted network", steps.calls.contains("wd"))
        assertTrue(env.said.any { it.startsWith("close-NETWORK") })
    }

    @Test
    fun aListenerTheUserNowWantsIsLeftOpenAndOnlyTheMarkerIsDropped() {
        val (steps, clock, env) = go(HopMarker(HopStage.ARM_SENT, 7)) { it.close = it.close.copy(offlineRecordingOn = true) }
        assertFalse("off-Wi-Fi recording's listener is never closed by the refresh", steps.calls.contains("close"))
        assertEquals(HopStage.NONE, clock.mk.stage)
        assertTrue(env.said.any { it == "marker-offline" })
    }
}
