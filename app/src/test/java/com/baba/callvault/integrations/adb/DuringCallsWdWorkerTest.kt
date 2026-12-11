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
import com.baba.callvault.utils.safelog.SafeLine
import kotlinx.coroutines.runBlocking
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
 * BabApps #124 (G04-E r1 findings 1 and 12): the worker's decisions with a fake phone. The owner's rules live here: only undo a switch we set,
 * never turn off what the user turned on, nothing is switched against a call or a recording we cannot see, a failed write gives no verdict.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuringCallsWdWorkerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before fun setUp() {
        SharedStateReset.resetAll()
        WirelessDebuggingModeStore.apply(AppPreferences(context), WirelessDebuggingMode.DURING_CALLS)
    }

    @After fun tearDown() { SharedStateReset.resetAll() }

    /** A phone for the worker: every read is a field, every action is recorded. The trust store is the real one. */
    private class FakeSteps(context: Context) : WorkSteps {
        val store = DuringCallsTrustStore(context)
        var active = true
        var call: Boolean? = false
        var recording: Boolean? = false
        var wifiNow = WifiState.CONNECTED
        var hash: String? = "net-a"
        var wd = WdState.OFF
        var wishNow = UserWdWish.WANTS_ON
        var blockedByAutoBlocker = false
        var write = AppWriteState.UNKNOWN
        var oursToRelease = true
        var writes = true
        var wdAfterWrite = WdState.ON
        var writeThrows = false
        val released = mutableListOf<String>()
        val said = mutableListOf<String>()
        var enableCalls = 0
        var told = 0
        var duringWrite: () -> Unit = {}

        override fun modeActive() = active
        override fun callUp() = call
        override fun recorderRecording() = recording
        override fun wifi() = wifiNow
        override fun networkHash() = hash
        override fun trust(hash: String?) = store.trustOf(hash)
        override fun refusedReprobeDue(hash: String?, nowWall: Long, afterReturn: Boolean) =
            store.refusedReprobeDue(hash, nowWall, DuringCallsWdPolicy.reprobeAgeMs(afterReturn))
        override fun wdNow() = wd
        override fun wish() = wishNow
        override fun autoBlocked() = blockedByAutoBlocker
        override fun writeState() = write
        override fun ledgerMayReleaseOwnOn() = oursToRelease
        override fun enableWd(): Boolean {
            enableCalls++
            duringWrite()
            if (writeThrows) error("write failed")
            if (writes) wd = wdAfterWrite
            return writes
        }
        override fun release(reason: String) { released += reason }
        override fun markTrusted(hash: String) = store.markTrusted(hash)
        override fun markRefused(hash: String, nowWall: Long) = store.markRefused(hash, nowWall)
        override fun tellRefused() { told++ }
        override fun say(key: String, line: SafeLine) { said += key }
    }

    private val t0 = 1_000L
    private val quiet = t0 + DuringCallsWdPolicy.RELEASE_IDLE_MS

    private fun fake() = FakeSteps(context).also { it.wd = WdState.ON } // the release tests start from "on"
    private fun probing() = FakeSteps(context)
    private fun probe(s: FakeSteps, now: Long = 5_000_000L, afterReturn: Boolean = false) =
        runBlocking { DuringCallsWd.probeIfDue(s, now, afterReturn, readBackDelayMs = 0L) }

    // ---- releaseIfIdle ----

    @Test fun `our own on is released once the call has been quiet for 30 seconds`() {
        val s = fake()
        DuringCallsWd.onCallSignal(nowElapsed = t0)
        DuringCallsWd.releaseIfIdle(s, quiet)
        assertEquals(listOf("call ended"), s.released)
    }

    @Test fun `the release closes the window, so a recorder death after it does not switch the switch back on`() {
        val s = fake()
        DuringCallsWd.onCallSignal(nowElapsed = t0)
        DuringCallsWd.releaseIfIdle(s, quiet)
        assertEquals(DuringCallsWdPolicy.Relaunch.STAND_DOWN, DuringCallsWd.relaunchVerdict(context, nowElapsed = quiet + 1))
    }

    @Test fun `an on the user turned on is never released`() {
        val s = fake().apply { oursToRelease = false }
        DuringCallsWd.onCallSignal(nowElapsed = t0)
        DuringCallsWd.releaseIfIdle(s, quiet + 10 * DuringCallsWdPolicy.RELEASE_IDLE_MS)
        assertTrue("the user's switch is left alone: ${s.released}", s.released.isEmpty())
    }

    @Test fun `a call that is up holds the release, and an unreadable call state holds it too`() {
        val s = fake()
        DuringCallsWd.onCallSignal(nowElapsed = t0)
        s.call = true
        DuringCallsWd.releaseIfIdle(s, quiet)
        s.call = null
        DuringCallsWd.releaseIfIdle(s, quiet)
        assertTrue(s.released.isEmpty())
        assertEquals(listOf("hold-CALL_UP", "hold-CALL_UNKNOWN"), s.said)
    }

    @Test fun `a recording that is running, or that cannot be read, holds the release`() {
        val s = fake()
        DuringCallsWd.onCallSignal(nowElapsed = t0)
        s.recording = true
        DuringCallsWd.releaseIfIdle(s, quiet)
        s.recording = null
        DuringCallsWd.releaseIfIdle(s, quiet)
        assertTrue(s.released.isEmpty())
        assertEquals(listOf("hold-RECORDING", "hold-RECORDING_UNKNOWN"), s.said)
    }

    @Test fun `less than 30 seconds after the last call signal nothing is released`() {
        val s = fake()
        DuringCallsWd.onCallSignal(nowElapsed = t0)
        DuringCallsWd.releaseIfIdle(s, quiet - 1)
        assertTrue(s.released.isEmpty())
        assertEquals(listOf("hold-TOO_SOON"), s.said)
    }

    @Test fun `a switch that already reads off is not released and says nothing`() {
        val s = fake().apply { wd = WdState.OFF }
        DuringCallsWd.onCallSignal(nowElapsed = t0)
        DuringCallsWd.releaseIfIdle(s, quiet)
        assertTrue(s.released.isEmpty() && s.said.isEmpty())
    }

    @Test fun `a phone that does not use the mode is never touched`() {
        val s = fake().apply { active = false }
        DuringCallsWd.onCallSignal(nowElapsed = t0)
        DuringCallsWd.releaseIfIdle(s, quiet)
        assertTrue(s.released.isEmpty() && s.said.isEmpty())
    }

    // ---- probeIfDue ----

    @Test fun `a network whose switch-on reads back on is trusted, then the switch is released`() {
        val s = probing()
        probe(s)
        assertEquals(DuringCallsWdPolicy.Trust.TRUSTED, s.store.trustOf("net-a"))
        assertEquals(listOf("network check"), s.released)
        assertEquals(0, s.told)
    }

    @Test fun `a network whose switch-on reads back off is refused, the user is told, and the switch is released`() {
        val s = probing().apply { wdAfterWrite = WdState.OFF }
        probe(s)
        assertEquals(DuringCallsWdPolicy.Trust.REFUSED, s.store.trustOf("net-a"))
        assertEquals(1, s.told)
        assertEquals(listOf("network check"), s.released)
    }

    @Test fun `a read-back that cannot be read gives no verdict and the network is asked again`() {
        val s = probing().apply { wdAfterWrite = WdState.UNKNOWN }
        probe(s)
        assertEquals(DuringCallsWdPolicy.Trust.NEVER_PROBED, s.store.trustOf("net-a"))
        assertEquals(0, s.told)
        assertEquals("our own switch-on is still released", listOf("network check"), s.released)
    }

    @Test fun `a probe write that did not happen gives no verdict, no notice and no release`() {
        val s = probing().apply { writes = false }
        probe(s)
        assertEquals(DuringCallsWdPolicy.Trust.NEVER_PROBED, s.store.trustOf("net-a"))
        assertEquals(0, s.told)
        assertTrue(s.released.isEmpty())
        assertTrue(s.said.contains("probe-not-written"))
    }

    @Test fun `no probe with a call up, or with a call state that cannot be read`() {
        for (call in listOf(true, null)) {
            val s = probing().apply { this.call = call }
            probe(s)
            assertEquals(0, s.enableCalls)
        }
    }

    @Test fun `no probe when the user turned it off, is being asked, or Auto Blocker holds the switch`() {
        for (change in listOf<(FakeSteps) -> Unit>({ it.wishNow = UserWdWish.WANTS_OFF }, { it.wishNow = UserWdWish.ASKING }, { it.blockedByAutoBlocker = true })) {
            val s = probing().also(change)
            probe(s)
            assertEquals(0, s.enableCalls)
        }
    }

    @Test fun `a network whose identity cannot be read is never judged`() {
        val s = probing().apply { hash = null }
        probe(s)
        assertEquals(0, s.enableCalls)
        assertTrue(s.said.contains("probe-unreadable"))
    }

    @Test fun `a trusted network is not probed again and a refused one waits for its time`() {
        val trusted = probing().also { it.store.markTrusted("net-a") }
        probe(trusted)
        assertEquals(0, trusted.enableCalls)
        val refused = probing().also { it.store.markRefused("net-a", 5_000_000L) }
        probe(refused, now = 5_000_000L + DuringCallsWdPolicy.REPROBE_REFUSED_MS - 1)
        assertEquals(0, refused.enableCalls)
        probe(refused, now = 5_000_000L + DuringCallsWdPolicy.REPROBE_REFUSED_MS)
        assertEquals(1, refused.enableCalls)
    }

    @Test fun `while the probe writes, our own switch-on is allowed through the gate, and afterwards the gate shuts again`() {
        val s = probing()
        var gateDuringWrite: Boolean? = null
        s.duringWrite = { gateDuringWrite = DuringCallsWd.idleBlocksEnable(context) }
        assertTrue("shut before", DuringCallsWd.idleBlocksEnable(context))
        probe(s)
        assertEquals("the probe's own write is not blocked", false, gateDuringWrite)
        assertTrue("shut after", DuringCallsWd.idleBlocksEnable(context))
    }

    @Test fun `a write that throws still shuts the gate again`() {
        val s = probing().apply { writeThrows = true }
        runCatching { probe(s) }
        assertTrue(DuringCallsWd.idleBlocksEnable(context))
    }

    // ---- a user's own on is not proof about the network (round 2 finding 3) ----

    @Test fun `a user-owned on never makes a network trusted, it may be a one-time allow`() {
        val s = probing().apply { wdAfterWrite = WdState.OFF }
        probe(s)
        assertEquals(DuringCallsWdPolicy.Trust.REFUSED, s.store.trustOf("net-a"))
        s.wd = WdState.ON            // the user turned it on (a one-time Allow answers the same way as Always allow)
        s.oursToRelease = false
        DuringCallsWd.noteUserOn(s)
        DuringCallsWd.noteUserOn(s)  // and a second read a tick later proves no more
        assertEquals(DuringCallsWdPolicy.Trust.REFUSED, s.store.trustOf("net-a"))
    }

    @Test fun `once the user's on is off again the network is judged by the probe, which is the only proof`() {
        val s = probing().also { it.store.markRefused("net-a", 5_000_000L) }
        s.wd = WdState.ON; s.oursToRelease = false
        probe(s, now = 5_000_000L + DuringCallsWdPolicy.REPROBE_AFTER_RETURN_MS, afterReturn = true)
        assertEquals("an on that is the user's is never written over", 0, s.enableCalls)
        s.wd = WdState.OFF
        probe(s, now = 5_000_000L + DuringCallsWdPolicy.REPROBE_AFTER_RETURN_MS, afterReturn = true)
        assertEquals(1, s.enableCalls)
        assertEquals(DuringCallsWdPolicy.Trust.TRUSTED, s.store.trustOf("net-a"))
    }

    // ---- the status line (round 2 finding 2) ----

    @Test fun `an unreadable network identity is its own state, not checking`() {
        val s = probing().apply { hash = null }
        runBlocking { DuringCallsWd.runWork(s, afterReturn = false, readBackDelayMs = 0L) }
        assertTrue(DuringCallsWd.networkUnreadableNow())
        assertEquals(null, DuringCallsWd.trustNow())
        s.hash = "net-a"
        runBlocking { DuringCallsWd.runWork(s, afterReturn = false, readBackDelayMs = 0L) }
        assertFalse(DuringCallsWd.networkUnreadableNow())
        s.wifiNow = WifiState.NOT_CONNECTED; s.hash = null
        runBlocking { DuringCallsWd.runWork(s, afterReturn = false, readBackDelayMs = 0L) }
        assertFalse("no Wi-Fi is not an unreadable network", DuringCallsWd.networkUnreadableNow())
    }

    @Test fun `the notice is refreshed when the worker changes what the status line would say, and only then`() {
        var refreshes = 0
        DuringCallsWd.onStatusChanged = { refreshes++ }
        val s = probing().also { it.store.markTrusted("net-a") }
        runBlocking { DuringCallsWd.runWork(s, afterReturn = false, readBackDelayMs = 0L) }
        assertEquals("null to trusted after a join or at process start", 1, refreshes)
        runBlocking { DuringCallsWd.runWork(s, afterReturn = false, readBackDelayMs = 0L) }
        assertEquals("nothing changed", 1, refreshes)
        s.hash = null
        runBlocking { DuringCallsWd.runWork(s, afterReturn = false, readBackDelayMs = 0L) }
        assertEquals("trusted to unreadable", 2, refreshes)
    }

    @Test fun `when the user comes back to the app a refused network is asked again after 2 minutes, not 6 hours`() {
        val s = probing().also { it.store.markRefused("net-a", 5_000_000L) }
        probe(s, now = 5_000_000L + DuringCallsWdPolicy.REPROBE_AFTER_RETURN_MS - 1, afterReturn = true)
        assertEquals(0, s.enableCalls)
        probe(s, now = 5_000_000L + DuringCallsWdPolicy.REPROBE_AFTER_RETURN_MS, afterReturn = true)
        assertEquals(1, s.enableCalls)
    }

    @Test fun `the status line reads the trust the worker saw, and a join forgets it`() {
        val s = probing().also { it.store.markTrusted("net-a") }
        assertEquals(null, DuringCallsWd.trustNow())
        runBlocking { DuringCallsWd.runWork(s, afterReturn = false, readBackDelayMs = 0L) }
        assertEquals(DuringCallsWdPolicy.Trust.TRUSTED, DuringCallsWd.trustNow())
        DuringCallsWd.onWifiJoined()
        assertEquals(null, DuringCallsWd.trustNow())
    }

    // ---- AdbShell.releaseWirelessDebugging's end-of-call branch ----

    @Test fun `the end of a call drops the only-transport rule, and no other caller does`() {
        var asked = 0
        val ordinary = { asked++; WirelessDebuggingPlan.KEEP_ONLY_TRANSPORT }
        assertEquals(WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD, AdbShell.releasePlan(ownDaemonStillUp = true, endOfCall = true, ordinary = ordinary))
        assertEquals("the ordinary plan is not even read at the end of a call", 0, asked)
        assertEquals(WirelessDebuggingPlan.KEEP_ONLY_TRANSPORT, AdbShell.releasePlan(ownDaemonStillUp = true, endOfCall = false, ordinary = ordinary))
        assertEquals(1, asked)
        assertEquals(WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD, AdbShell.releasePlan(ownDaemonStillUp = false, endOfCall = false, ordinary = ordinary))
        assertEquals(1, asked)
    }
}
