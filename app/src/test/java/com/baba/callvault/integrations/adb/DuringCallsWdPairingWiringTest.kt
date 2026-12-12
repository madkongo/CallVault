/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.SafeLine
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #496 (design E2 §1.4 T1): the pairing refresh runs in the worker pass that is about to release our own Wireless debugging after a
 * call, BEFORE the release, and only when the release hold has cleared. The close pass runs on every worker pass. Order is the whole point:
 * the call's own connection is what the refresh reads and closes over.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuringCallsWdPairingWiringTest {

    private class Steps : WorkSteps {
        val order = mutableListOf<String>()
        var call: Boolean? = false
        var recording: Boolean? = false
        var oursToRelease = true
        var wd = WdState.ON
        override fun modeActive() = true
        override fun callUp() = call
        override fun recorderRecording() = recording
        override fun wifi() = WifiState.CONNECTED
        override fun networkHash(): String? = "net"
        override fun trust(hash: String?) = DuringCallsWdPolicy.Trust.TRUSTED
        override fun refusedReprobeDue(hash: String?, nowWall: Long, afterReturn: Boolean) = false
        override fun wdNow() = wd
        override fun wish() = UserWdWish.WANTS_ON
        override fun autoBlocked() = false
        override fun writeState() = AppWriteState.UNKNOWN
        override fun ledgerMayReleaseOwnOn() = oursToRelease
        override fun enableWd(): Boolean { order += "enable"; return true }
        override fun release(reason: String) { order += "release" }
        override fun markTrusted(hash: String) {}
        override fun markRefused(hash: String, nowWall: Long) {}
        override fun tellRefused() {}
        override fun say(key: String, line: SafeLine) {}
        override suspend fun pairingClosePass() { order += "close-pass" }
        override suspend fun pairingRefreshBeforeRelease() { order += "refresh" }
        override suspend fun pairingAlarmRefresh() { order += "alarm" }
        override fun pairingPlan() { order += "plan" }
    }

    private val t0 = 1_000L
    private val quiet = t0 + DuringCallsWdPolicy.RELEASE_IDLE_MS

    @Before fun setUp() { DuringCallsWd.forgetForTest() }
    @After fun tearDown() { DuringCallsWd.forgetForTest() }

    @Test
    fun theRefreshRunsBeforeTheReleaseOnceTheHoldHasCleared() {
        val s = Steps()
        DuringCallsWd.onCallSignal(nowElapsed = t0)
        runBlocking { DuringCallsWd.releaseWithPairingRefresh(s, quiet) }
        assertEquals(listOf("refresh", "release"), s.order)
    }

    @Test
    fun aCallStillUpHoldsBothTheRefreshAndTheRelease() {
        val s = Steps().apply { call = true }
        DuringCallsWd.onCallSignal(nowElapsed = t0)
        runBlocking { DuringCallsWd.releaseWithPairingRefresh(s, quiet) }
        assertTrue(s.order.isEmpty())
    }

    @Test
    fun anUnreadableCallStateHoldsThemToo() {
        val s = Steps().apply { call = null }
        DuringCallsWd.onCallSignal(nowElapsed = t0)
        runBlocking { DuringCallsWd.releaseWithPairingRefresh(s, quiet) }
        assertTrue(s.order.isEmpty())
    }

    @Test
    fun aSwitchTheUserTurnedOnGetsNoRefreshAndNoRelease() {
        val s = Steps().apply { oursToRelease = false }
        DuringCallsWd.onCallSignal(nowElapsed = t0)
        runBlocking { DuringCallsWd.releaseWithPairingRefresh(s, quiet + 10 * DuringCallsWdPolicy.RELEASE_IDLE_MS) }
        assertTrue(s.order.isEmpty())
    }

    @Test
    fun beforeTheQuietTimeHasPassedNothingRuns() {
        val s = Steps()
        DuringCallsWd.onCallSignal(nowElapsed = t0)
        runBlocking { DuringCallsWd.releaseWithPairingRefresh(s, t0 + 1_000L) }
        assertTrue(s.order.isEmpty())
    }

    @Test
    fun theClosePassRunsOnEveryWorkerPass() {
        val s = Steps().apply { wd = WdState.OFF }
        runBlocking { DuringCallsWd.runWork(s, afterReturn = false, readBackDelayMs = 0L) }
        assertTrue("close pass on the pass: ${s.order}", s.order.contains("close-pass"))
    }

    @Test
    fun anAlarmRequestRunsTheAlarmRefreshOnceAndReleasesItsWakelock() {
        var released = 0
        val s = Steps().apply { wd = WdState.OFF }
        DuringCallsWd.stageAlarmWake(PairingWake { released++ })
        runBlocking { DuringCallsWd.runWork(s, afterReturn = false, readBackDelayMs = 0L) }
        assertEquals(1, s.order.count { it == "alarm" })
        assertEquals(1, released)
        runBlocking { DuringCallsWd.runWork(s, afterReturn = false, readBackDelayMs = 0L) }
        assertEquals("a second pass has no alarm to run", 1, s.order.count { it == "alarm" })
    }

    @Test
    fun theWakelockIsReleasedEvenWhenTheAlarmRefreshThrows() {
        var released = 0
        val base = Steps().apply { wd = WdState.OFF }
        val s = object : WorkSteps by base {
            override suspend fun pairingAlarmRefresh() { error("boom") }
        }
        DuringCallsWd.stageAlarmWake(PairingWake { released++ })
        runCatching { runBlocking { DuringCallsWd.runWork(s, afterReturn = false, readBackDelayMs = 0L) } }
        assertEquals(1, released)
    }

    @Test
    fun aSecondAlarmWhileOneWaitsReleasesTheOlderWakelock() {
        var first = 0
        var second = 0
        DuringCallsWd.stageAlarmWake(PairingWake { first++ })
        DuringCallsWd.stageAlarmWake(PairingWake { second++ })
        assertEquals(1, first)
        assertEquals(0, second)
    }

    @Test
    fun everyWorkerPassPlansTheAlarmLast() {
        val s = Steps().apply { wd = WdState.OFF }
        runBlocking { DuringCallsWd.runWork(s, afterReturn = false, readBackDelayMs = 0L) }
        assertEquals("plan", s.order.last())
    }
}
