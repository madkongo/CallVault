/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.guards.GuardKit
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Audit #4 (a17transport): a stuck adbd is noticed and recovered within seconds of an event, before a call needs it. */
class AdbdEarlyCheckTest {

    @Test
    fun `an early check runs only where the ADB transport is in use, recording is on and the recorder is down`() {
        assertTrue(AdbdEarlyCheckPolicy.shouldRun(usesAdb = true, recordingSwitchedOff = false, recorderAlive = false))
        assertFalse(AdbdEarlyCheckPolicy.shouldRun(usesAdb = false, recordingSwitchedOff = false, recorderAlive = false))
        assertFalse(AdbdEarlyCheckPolicy.shouldRun(usesAdb = true, recordingSwitchedOff = true, recorderAlive = false))
        assertFalse("a live recorder proves adbd is up", AdbdEarlyCheckPolicy.shouldRun(usesAdb = true, recordingSwitchedOff = false, recorderAlive = true))
    }

    @Test
    fun `a first stopped sighting is confirmed by a second look, a running or twice-seen one is not`() {
        val first = AdbdStoppedStreak(checks = 1, stoppedForMs = 0)
        assertTrue(AdbdEarlyCheckPolicy.needsConfirmingLook(AdbdState.STOPPED, first))
        assertFalse(AdbdEarlyCheckPolicy.needsConfirmingLook(AdbdState.STOPPED, AdbdStoppedStreak(2, 12_000)))
        assertFalse(AdbdEarlyCheckPolicy.needsConfirmingLook(AdbdState.RUNNING, AdbdStoppedStreak(0, 0)))
        assertFalse(AdbdEarlyCheckPolicy.needsConfirmingLook(AdbdState.UNKNOWN, AdbdStoppedStreak(0, 0)))
    }

    @Test
    fun `the confirming look lands after the stop counts as stuck`() {
        assertTrue(AdbdEarlyCheckPolicy.CONFIRM_DELAY_MS > AdbdRevivalPolicy.STUCK_AFTER_MS)
        assertTrue(AdbdEarlyCheckPolicy.CONFIRM_DELAY_MS >= AdbdStoppedTracker.MIN_GAP_MS)
    }

    @Test
    fun `events that arrive together are one check`() {
        val gate = AdbdEarlyCheckPolicy.Gate()
        assertTrue(gate.admit(1_000L))
        assertFalse(gate.admit(1_000L + AdbdEarlyCheckPolicy.MIN_GAP_MS - 1))
        assertTrue(gate.admit(1_000L + AdbdEarlyCheckPolicy.MIN_GAP_MS))
    }

    @Test
    fun `two stopped looks 10 s apart with both switches on are a stuck adbd that is cycled`() {
        // Evidence is strong: USB on, WD on, adbd stopped on two spaced looks. It no longer waits 30 s.
        assertEquals(10_000L, AdbdRevivalPolicy.STUCK_AFTER_MS)
        assertEquals(
            AdbdRevival.CYCLE_WIRELESS_DEBUGGING,
            AdbdRevivalPolicy.decide(AdbdState.STOPPED, true, true, WifiState.CONNECTED, true, stoppedStreak = AdbdStoppedStreak(2, 10_000)),
        )
        assertEquals(
            AdbdRevival.NOTHING,
            AdbdRevivalPolicy.decide(AdbdState.STOPPED, true, true, WifiState.CONNECTED, true, stoppedStreak = AdbdStoppedStreak(2, 9_999)),
        )
    }

    private val svc: String = listOf(
        "src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt",
        "app/src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt",
    ).map(::File).first { it.exists() }.readText()

    @Test
    fun `screen on, USB state, Wi-Fi join and a recorder death each ask for an early check`() {
        val screen = svc.substring(svc.indexOf("private val screenReceiver"), svc.indexOf("private fun restartObservationWindow"))
        assertTrue(screen.contains("AdbdEarlyCheckTrigger.SCREEN_ON"))
        assertTrue(screen.contains("AdbdEarlyCheckTrigger.USB_STATE_CHANGED"))
        val wifi = svc.substring(svc.indexOf("private val wifiJoinCallback"), svc.indexOf("private val relaunchAfterWifiJoin"))
        assertTrue(wifi.contains("AdbdEarlyCheckTrigger.WIFI_JOINED"))
        val died = svc.substring(svc.indexOf("private fun onDaemonDiedImmediate"), svc.indexOf("private fun readUsbDefaultIfStillUnknown"))
        assertTrue(died.contains("AdbdEarlyCheckTrigger.RECORDER_DIED"))
        assertTrue(svc.contains("android.hardware.usb.action.USB_STATE"))
    }

    @Test
    fun `the early check is gated, logged, revives through the guarded path and confirms once`() {
        val body = GuardKit.blockFrom(svc, svc.indexOf("private fun requestEarlyAdbdCheck("))
        assertTrue(body.contains("AdbdEarlyCheckPolicy.shouldRun("))
        assertTrue(body.contains("earlyAdbdGate.admit("))
        assertTrue(body.contains("TransportTimeline.event("))
        assertTrue(body.contains("AdbShell.reviveAdbdIfStopped("))
        assertTrue(body.contains("AdbdEarlyCheckPolicy.needsConfirmingLook("))
        assertTrue(body.contains("AdbdEarlyCheckPolicy.CONFIRM_DELAY_MS"))
    }

    @Test
    fun `an early check never writes Wireless debugging on while a refusal stands`() {
        assertFalse(AdbdEarlyCheckPolicy.mayEnableWirelessDebugging(usesAdb = true, refusalStands = true))
        assertTrue(AdbdEarlyCheckPolicy.mayEnableWirelessDebugging(usesAdb = true, refusalStands = false))
        assertFalse(AdbdEarlyCheckPolicy.mayEnableWirelessDebugging(usesAdb = false, refusalStands = false))
        val body = GuardKit.blockFrom(svc, svc.indexOf("private fun requestEarlyAdbdCheck("))
        assertTrue(body.contains("refusalLatch.blocks("))
        assertTrue(body.contains("mayEnable = AdbdEarlyCheckPolicy.mayEnableWirelessDebugging("))
    }

    @Test
    fun `the settle step uses the one immutable off moment`() {
        assertFalse(svc.contains("pendingOffAtMs"))
    }

    // --- G04-B, #411 / #353 (design W1-G04 §2.4) ---

    @Test fun `a ring bypasses the 15 s gate, every other trigger keeps it`() {
        assertTrue(AdbdEarlyCheckPolicy.bypassesGate(AdbdEarlyCheckTrigger.RINGING))
        for (t in AdbdEarlyCheckTrigger.entries - AdbdEarlyCheckTrigger.RINGING) assertFalse(t.name, AdbdEarlyCheckPolicy.bypassesGate(t))
    }

    @Test fun `a dead recorder at screen-on or at the ring is relaunched at once, the other triggers keep their own paths`() {
        assertTrue(AdbdEarlyCheckPolicy.relaunchesAtOnce(AdbdEarlyCheckTrigger.SCREEN_ON))
        assertTrue(AdbdEarlyCheckPolicy.relaunchesAtOnce(AdbdEarlyCheckTrigger.RINGING))
        assertFalse(AdbdEarlyCheckPolicy.relaunchesAtOnce(AdbdEarlyCheckTrigger.WIFI_JOINED))
        assertFalse(AdbdEarlyCheckPolicy.relaunchesAtOnce(AdbdEarlyCheckTrigger.USB_STATE_CHANGED))
        assertFalse("the death path relaunches on its own", AdbdEarlyCheckPolicy.relaunchesAtOnce(AdbdEarlyCheckTrigger.RECORDER_DIED))
    }

    @Test fun `the ring hook reaches a live keep-alive and says when there is none`() {
        val before = RecorderRingPing.handler
        try {
            RecorderRingPing.handler = null
            assertFalse(RecorderRingPing.onRinging())
            var rang = 0
            RecorderRingPing.handler = { rang++ }
            assertTrue(RecorderRingPing.onRinging())
            assertEquals(1, rang)
        } finally {
            RecorderRingPing.handler = before
        }
    }

    private fun block(src: String, header: String): String {
        val start = src.indexOf(header)
        assertTrue("$header not found", start >= 0)
        val open = src.indexOf('{', start)
        var depth = 0
        for (i in open until src.length) {
            when (src[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) return src.substring(start, i + 1) } }
        }
        error("unbalanced braces after $header")
    }

    @Test fun `the early check pings through the bounded helper, bypasses the gate on a ring and relaunches through the keep-alive's own path`() {
        val fn = block(svc, "private fun requestEarlyAdbdCheck(")
        val facts = block(svc, "private fun earlyLookFacts(")
        assertTrue(fn.contains("earlyLookFacts(trigger, confirming)"))
        assertTrue(facts.contains("RecorderReach.ping"))
        assertFalse("the unbounded ping is gone from the early check", fn.contains("isDaemonAlive()") || facts.contains("isDaemonAlive()"))
        assertTrue(fn.contains("AdbdEarlyCheckPolicy.bypassesGate(trigger)"))
        assertTrue(facts.contains("AdbdEarlyCheckPolicy.relaunchFor(trigger, ping, confirming, recordingOff)"))
        assertTrue("one relaunch path (one recorder host)", fn.contains("maybeRewarm(force = force)"))
        assertFalse("no second launcher path", fn.contains("RecorderServerLauncher") || fn.contains("CallBringUp"))
        assertTrue(svc.contains("RecorderRingPing.handler = ringHandler"))
        assertTrue(svc.contains("if (RecorderRingPing.handler === ringHandler) RecorderRingPing.handler = null"))
        assertTrue(block(svc, "private val ringHandler").contains("AdbdEarlyCheckTrigger.RINGING"))
    }

    @Test fun `a ringing call asks the keep-alive at once`() {
        val csm = listOf(
            "src/main/java/com/baba/callvault/services/call/CallSessionManager.kt",
            "app/src/main/java/com/baba/callvault/services/call/CallSessionManager.kt",
        ).map(::File).first { it.exists() }.readText()
        // G04-E r1: the ring now goes through onCallSignal(ringing = true), which asks for every ring in every mode (RecorderRingPingTest proves it).
        assertTrue(csm.contains("val ringing = receivedCallState == TelephonyManager.CALL_STATE_RINGING"))
        assertTrue(csm.contains("com.baba.callvault.integrations.adb.RecorderRingPing.onCallSignal(appContext, ringing)"))
    }

    // --- Round 2, M3 ---

    @Test fun `only a ping that proves the recorder gone relaunches, a ring forces it, a screen-on keeps the throttle and back-off`() {
        val ring = AdbdEarlyCheckTrigger.RINGING
        val screen = AdbdEarlyCheckTrigger.SCREEN_ON
        fun r(t: AdbdEarlyCheckTrigger, p: RecorderReach.Ping, confirming: Boolean = false, off: Boolean = false) = AdbdEarlyCheckPolicy.relaunchFor(t, p, confirming, off)
        assertEquals(AdbdEarlyCheckPolicy.Relaunch.FORCED, r(ring, RecorderReach.Ping.NO_BINDER))
        assertEquals(AdbdEarlyCheckPolicy.Relaunch.FORCED, r(ring, RecorderReach.Ping.DEAD))
        assertEquals(AdbdEarlyCheckPolicy.Relaunch.NORMAL, r(screen, RecorderReach.Ping.NO_BINDER))
        assertEquals(AdbdEarlyCheckPolicy.Relaunch.NORMAL, r(screen, RecorderReach.Ping.DEAD))
        for (p in listOf(RecorderReach.Ping.TIMED_OUT, RecorderReach.Ping.BUSY, RecorderReach.Ping.FAILED, RecorderReach.Ping.ALIVE)) {
            assertEquals(p.name, AdbdEarlyCheckPolicy.Relaunch.NONE, r(ring, p))
            assertEquals(p.name, AdbdEarlyCheckPolicy.Relaunch.NONE, r(screen, p))
        }
        assertEquals(AdbdEarlyCheckPolicy.Relaunch.NONE, r(ring, RecorderReach.Ping.DEAD, confirming = true))
        assertEquals(AdbdEarlyCheckPolicy.Relaunch.NONE, r(ring, RecorderReach.Ping.DEAD, off = true))
        assertEquals(AdbdEarlyCheckPolicy.Relaunch.NONE, r(AdbdEarlyCheckTrigger.WIFI_JOINED, RecorderReach.Ping.DEAD))
    }

    @Test fun `only a forced relaunch skips the keep-alive's throttle, failure cap and back-off`() {
        val fn = block(svc, "private fun requestEarlyAdbdCheck(")
        assertTrue(fn.contains("val force = relaunch == AdbdEarlyCheckPolicy.Relaunch.FORCED"))
        assertTrue(fn.contains("maybeRewarm(force = force)"))
        assertFalse(fn.contains("maybeRewarm(force = true)"))
        // maybeRewarm resets the open-port failures and skips the back-off only when forced.
        val rewarm = block(svc, "private fun maybeRewarm(")
        assertTrue(rewarm.contains("if (force) openPortFailures.reset()"))
        assertTrue(rewarm.contains("if (!force) {"))
        val ring = block(svc, "private val ringHandler")
        assertTrue(ring.contains("ringGate.admit("))
        // The sentence moved to its template (BabApps #484 R3B): the ring says it through the template, and the template keeps the words.
        assertTrue(ring.contains("KeepAliveLines.TL_RING_NO_PING"))
        assertEquals("ringing: no recorder ping at the ring in Shizuku mode", com.baba.callvault.utils.safelog.templates.KeepAliveLines.TL_RING_NO_PING.text)
    }
}
