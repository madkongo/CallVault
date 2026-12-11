/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Trigger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * rf/g04-e2 round 5 (BabApps #496): (1) a switch change or the app opening starts a close pass; (2) a hop that ends with its listener still open
 * plans a close alarm and tells the user at once; (3) every alarm retry backs off and stops, not only the network one; (4) 4753 is not posted for a
 * port nothing listens on.
 */
class PairingR5Test {
    private val minute = 60_000L
    private val hour = PairingRefreshPolicy.HOUR_MS
    private val day = 24 * hour
    private val now = 10_000_000_000_000L
    private val lastRead = now - 6 * day - 2 * hour

    // ---- 1. the triggers ----

    private fun source(path: String): String {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "app/src/main/java/com/baba/callvault/$path").exists() }
        return File(root, "app/src/main/java/com/baba/callvault/$path").readText()
    }

    /** The text of the block that opens at the first `{` after [start] in [text], found by brace matching. */
    private fun block(text: String, start: String): String {
        val at = text.indexOf(start)
        assertTrue("$start not found", at >= 0)
        val open = text.indexOf('{', at)
        var depth = 0
        for (i in open until text.length) {
            if (text[i] == '{') depth++
            if (text[i] == '}' && --depth == 0) return text.substring(open, i + 1)
        }
        error("unbalanced after $start")
    }

    @Test
    fun theUsbDebuggingObserverStartsAClosePassWithTheSwitchTrigger() {
        val b = block(source("services/recording/DaemonKeepAliveService.kt"), "private val usbDebuggingObserver")
        assertTrue(b, b.contains("requestPairingClose") && b.contains("CloseTrigger.SWITCH_CHANGED"))
    }

    @Test
    fun theWirelessDebuggingObserverStartsAClosePassWithTheSwitchTrigger() {
        val b = block(source("services/recording/DaemonKeepAliveService.kt"), "private val wirelessDebuggingObserver")
        assertTrue(b, b.contains("requestPairingClose") && b.contains("CloseTrigger.SWITCH_CHANGED"))
    }

    @Test
    fun theAppOpeningStartsAClosePassWhateverTheMode() {
        val text = source("MainActivity.kt")
        assertTrue(text.contains("requestPairingClose(applicationContext, com.baba.callvault.integrations.adb.PairingRefreshRunner.CloseTrigger.APP_START)"))
    }

    @Test
    fun theNewTriggersAreUrgentSoAStoodDownPassAsksAfterFiveMinutes() {
        assertTrue(PairingRefreshRunner.CloseTrigger.SWITCH_CHANGED.urgent)
        assertTrue(PairingRefreshRunner.CloseTrigger.APP_START.urgent)
        assertFalse(PairingRefreshRunner.CloseTrigger.PASS.urgent)
        val up = PairingClosePass.Inputs(
            modeActive = false, marker = HopMarker(HopStage.ARM_SENT, 7), bootCount = 7, callBusy = false, wifiConnected = true, networkTrusted = true,
            adbdUp = true, gateRefuses = false, blocked = false, wdOnNotOurs = false, lastTryWall = now - 6 * minute, nowWall = now,
            closeTries = PairingClosePass.MAX_TRIES, urgent = true,
        )
        assertEquals(PairingClosePass.Verdict.RUN, PairingClosePass.decide(up).verdict)
    }

    // ---- 2. a hop whose close failed ----

    @Test
    fun aHopThatEndsWithItsListenerOpenPlansAFiveMinuteCloseAlarmAndTellsTheUserOnce() {
        val clock = MemClock().apply { last = lastRead; src = ClockSource.READ }
        val env = ScriptEnv(clock, now).apply { preConnectRead = PairingRead.Found(lastRead) }
        val steps = object : ScriptSteps(clock) { override fun nowWall() = now + nowMs }
        steps.truth = ArrayDeque(listOf(PairingRead.Found(lastRead), PairingRead.Found(now + 1_000L)))
        steps.closes = ArrayDeque(List(10) { CloseResult.FAILED })
        runBlocking { PairingRefresh.run(Trigger.ALARM, env, steps, clock) }
        assertEquals("the marker is still open: ${steps.calls}", HopStage.ARM_SENT, clock.mk.stage)
        assertTrue("the next alarm is the close retry, never the refresh a week away: ${env.rearmed}", env.rearmed.last() <= now + 5 * minute + steps.nowMs)
        assertEquals("told when the in-hop close fails, once", 1, steps.stuckTold)
    }

    // ---- 3. every retry backs off and stops ----

    private fun wakes(clock: MemClock, env: ScriptEnv, start: Long, limit: Int = 60): Int {
        env.now = start
        var n = 0
        while (n < limit) {
            n++
            val before = env.rearmed.size
            val steps = object : ScriptSteps(clock) { override fun nowWall() = env.now + nowMs }
            steps.truth = ArrayDeque(listOf(PairingRead.Found(lastRead)))
            runBlocking { PairingRefresh.run(Trigger.ALARM, env, steps, clock) }
            if (env.rearmed.size == before) break
            env.now = env.rearmed.last()
        }
        return n
    }

    private val refusals: List<Pair<String, (ScriptEnv) -> Unit>> = listOf(
        "gate" to { e: ScriptEnv -> e.gate = true },
        "blocked" to { e: ScriptEnv -> e.blockedIn = true },
        "notours" to { e: ScriptEnv -> e.notOursIn = true },
    )

    @Test
    fun withNoClockAnyRefusedVerdictStopsAfterAFewAlarmsAndSaysSo() {
        for ((name, apply) in refusals) {
            val clock = MemClock()
            val env = ScriptEnv(clock, now).apply { preConnectRead = PairingRead.Unreadable(PairingRead.Why.BINARY_KEYSTORE); apply(this) }
            val n = wakes(clock, env, now)
            assertTrue("$name: $n alarms, must be finite and few", n <= 6)
            assertTrue("$name: the stop is logged: ${env.said}", env.said.any { it.startsWith("no-clock-gave-up|") })
        }
    }

    @Test
    fun onTheDueDayARefusedVerdictWakesThePhoneAtMostSixTimes() {
        for ((name, apply) in refusals) {
            val clock = MemClock().apply { last = lastRead; src = ClockSource.READ }
            val env = ScriptEnv(clock, now).apply { preConnectRead = PairingRead.Found(lastRead); apply(this) }
            val n = wakes(clock, env, PairingAlarmPlan.dueAt(lastRead, 7 * day))
            assertTrue("$name: $n wake-ups on the due day", n <= 6)
            assertTrue("$name: it did try", n >= 2)
        }
    }

    // ---- 4. 4753 when nothing listens ----

    @Test
    fun aStoodDownPassWithAdbdDownDoesNotPostThePortOpenNotice() {
        val clock = MemClock().apply { mk = HopMarker(HopStage.ARM_SENT, 7); tries = PairingClosePass.MAX_TRIES; tried = now - 2 * hour }
        val env = ScriptEnv(clock, now).apply {
            closeIn = closeIn.copy(adbdUp = false)
        }
        val steps = object : ScriptSteps(clock) { override fun nowWall() = now + nowMs }
        runBlocking { PairingRefresh.closeOnly(env, steps, clock) }
        assertEquals(0, steps.stuckTold)
    }
}
