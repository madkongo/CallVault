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
import com.baba.callvault.guards.GuardKit
import com.baba.callvault.testing.SharedStateReset
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines
import java.io.File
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
 * BabApps #124 (G04-E r1 findings 2, 7 and 11): in "only during calls" a dial, an off-hook and an app call's first sign arm the recorder like
 * a ring does; no other mode changes; a missing keep-alive is said in the always-on log.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderRingPingTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private var armed = 0

    @Before fun setUp() {
        SharedStateReset.resetAll()
        RecorderRingPing.handler = { armed++ }
    }

    @After fun tearDown() { SharedStateReset.resetAll() }

    private fun choose() = WirelessDebuggingModeStore.apply(AppPreferences(context), WirelessDebuggingMode.DURING_CALLS)

    @Test fun `a dial or an off-hook arms the recorder in only during calls`() {
        choose()
        assertTrue(RecorderRingPing.onCallSignal(context, ringing = false, nowElapsed = 100_000L))
        assertEquals(1, armed)
    }

    @Test fun `the signals of one call arm once, and a later call arms again`() {
        choose()
        RecorderRingPing.onCallSignal(context, ringing = false, nowElapsed = 100_000L)
        RecorderRingPing.onCallSignal(context, ringing = false, nowElapsed = 100_000L + RecorderRingPing.SAME_CALL_MS - 1)
        assertEquals(1, armed)
        RecorderRingPing.onCallSignal(context, ringing = false, nowElapsed = 100_000L + RecorderRingPing.SAME_CALL_MS)
        assertEquals(2, armed)
    }

    @Test fun `a dial, the call ending, and a redial inside 30 seconds asks again`() {
        choose()
        RecorderRingPing.onCallSignal(context, ringing = false, nowElapsed = 100_000L)
        RecorderRingPing.onCallIdle()
        assertTrue(RecorderRingPing.onCallSignal(context, ringing = false, nowElapsed = 105_000L))
        assertEquals("the second call is its own call", 2, armed)
    }

    @Test fun `an ask the keep-alive dropped is not remembered, so the next sign asks again`() {
        choose()
        RecorderRingPing.onCallSignal(context, ringing = false, nowElapsed = 100_000L)
        RecorderRingPing.notStarted()
        RecorderRingPing.onCallSignal(context, ringing = false, nowElapsed = 101_000L)
        assertEquals(2, armed)
    }

    @Test fun `a ring always asks, in every mode`() {
        assertTrue(RecorderRingPing.onCallSignal(context, ringing = true, nowElapsed = 100_000L))
        assertEquals(1, armed)
        choose()
        RecorderRingPing.onCallSignal(context, ringing = true, nowElapsed = 100_001L)
        assertEquals("a second ring inside the call's window is still asked (the keep-alive's own 3 s gate dedupes)", 2, armed)
    }

    @Test fun `no other mode changes, a dial or an off-hook asks nothing`() {
        assertFalse(RecorderRingPing.onCallSignal(context, ringing = false, nowElapsed = 100_000L))
        assertEquals(0, armed)
    }

    @Test fun `with no keep-alive running, a call in only during calls says so in the always-on log`() {
        choose()
        RecorderRingPing.handler = null
        assertFalse(RecorderRingPing.onCallSignal(context, ringing = false, nowElapsed = 100_000L))
        val log = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, log.contains(SafeLine.of(KeepAliveLines.TL_CALL_NO_KEEPALIVE).render()))
    }

    @Test fun `with no keep-alive running, another mode logs nothing`() {
        RecorderRingPing.handler = null
        assertFalse(RecorderRingPing.onCallSignal(context, ringing = false, nowElapsed = 100_000L))
        val log = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertFalse(log, log.contains(SafeLine.of(KeepAliveLines.TL_CALL_NO_KEEPALIVE).render()))
    }

    // ---- the real wiring: every path of a call's first sign reaches it ----

    private fun bodyOf(path: String, marker: String): String {
        val src = File("src/main/java/com/baba/callvault/$path").readText()
        val masked = GuardKit.clean(src).masked
        val at = masked.indexOf(marker)
        require(at >= 0) { "marker not found: $marker" }
        val open = masked.indexOf('{', masked.indexOf(')', at))
        var depth = 0
        for (i in open until masked.length) {
            when (masked[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return masked.substring(open, i + 1)
            }
        }
        error("unbalanced braces after $marker")
    }

    @Test fun `a dial, an off-hook, an app call's ring and an app call's detection all reach the ping`() {
        val dial = bodyOf("services/call/CallSessionManager.kt", "fun handleNewOutgoingCall(")
        assertTrue(dial.contains("RecorderRingPing.onCallSignal(appContext, ringing = false)"))
        val phone = bodyOf("services/call/CallSessionManager.kt", "fun handlePhoneState(")
        assertTrue(phone.contains("RecorderRingPing.onCallSignal(appContext, ringing)"))
        val ringListener = bodyOf("services/recording/VoipRingListenerService.kt", "override fun onNotificationPosted(")
        assertTrue(ringListener.contains("RecorderRingPing.onCallSignal("))
        val detector = File("src/main/java/com/baba/callvault/services/recording/VoipCallDetector.kt").readText()
        assertTrue(detector.contains("RecorderRingPing.onCallSignal(context, ringing = false)"))
    }

    @Test fun `the end of a phone call and of an app call both clear the same-call memory, and the keep-alive reports a dropped ask`() {
        val phone = bodyOf("services/call/CallSessionManager.kt", "fun handlePhoneState(")
        assertTrue(phone.contains("RecorderRingPing.onCallIdle()"))
        val detector = File("src/main/java/com/baba/callvault/services/recording/VoipCallDetector.kt").readText()
        assertTrue(detector.split("RecorderRingPing.onCallIdle()").size - 1 >= 2)
        val check = bodyOf("services/recording/DaemonKeepAliveService.kt", "private fun requestEarlyAdbdCheck(")
        assertTrue(check.contains("RecorderRingPing.notStarted()"))
    }

    @Test fun `the keep-alive's stand-down and the ring veto sit after the cheap checks, in the order the design wants`() {
        val check = bodyOf("services/recording/DaemonKeepAliveService.kt", "private fun requestEarlyAdbdCheck(")
        val standDown = check.indexOf("duringCallsStandsDown(trigger)")
        val shouldRun = check.indexOf("AdbdEarlyCheckPolicy.shouldRun(")
        val veto = check.indexOf("DuringCallsWd.vetoRing(")
        val thread = check.indexOf("Thread {")
        // The stand-down reads preferences, so it runs first INSIDE the worker thread (RefusalCaptureTest: no main-thread reads),
        // still before the recorder-alive check and the ring veto.
        assertTrue("the stand-down is inside the thread", thread in 0 until standDown)
        assertTrue("the stand-down comes before the recorder-alive check", standDown < shouldRun)
        assertTrue("the ring veto comes after the recorder-alive check, so a recorder that is up is never vetoed", shouldRun in 0 until veto)
        assertTrue(veto > thread)
        val standDownFn = bodyOf("services/recording/DaemonKeepAliveService.kt", "private fun duringCallsStandsDown(")
        assertTrue("only a ring is exempt from the stand-down", standDownFn.contains("AdbdEarlyCheckTrigger.RINGING"))
    }
}
