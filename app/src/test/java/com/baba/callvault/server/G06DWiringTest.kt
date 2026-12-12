/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.ShizukuBind
import com.baba.callvault.services.recording.DeathStreakLine
import com.baba.callvault.services.recording.ShizukuNoBinderStreak
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G06-D r1 (#366, #367, #277): every call site of the new diagnostics is pinned, so removing one goes red. The behavioural ones run the real
 * entry point; the rest read the production source with brace matching (never a fixed window).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class G06DWiringTest {
    @Before fun before() { ShizukuNoBinderStreak.reset(); DeathStreakLine.shared.reset() }
    @After fun after() { ShizukuNoBinderStreak.reset(); DeathStreakLine.shared.reset() }

    private fun src(rel: String): String {
        val f = listOf("app/src/main/java/com/baba/callvault/$rel", "src/main/java/com/baba/callvault/$rel").map { File(it) }.first { it.exists() }
        return f.readText()
    }

    /** The body of the first `fun <name>(` in [text], found by matching braces. */
    private fun body(text: String, name: String): String {
        val at = text.indexOf("fun $name(")
        assertTrue("$name not found", at >= 0)
        val open = text.indexOf('{', at)
        var depth = 0
        var i = open
        while (i < text.length) {
            if (text[i] == '{') depth++
            if (text[i] == '}') { depth--; if (depth == 0) return text.substring(open, i + 1) }
            i++
        }
        error("unbalanced $name")
    }

    @Test
    fun `a recorder binder arriving starts a death streak's lifetime and ends a Shizuku no-binder streak`() {
        repeat(2) { ShizukuNoBinderStreak.onBindOutcome(ShizukuBind.BindTimedOut, 10_000L) }
        val svc = io.mockk.mockk<IRecorderService>(relaxed = true)
        RecorderConnection.onBinderReceived(svc)
        try {
            assertEquals("the binder ended the no-binder streak", 0, ShizukuNoBinderStreak.count())
            DeathStreakLine.shared.onDeath(android.os.SystemClock.elapsedRealtime() + 1) {
                DeathStreakLine.Facts(null, com.baba.callvault.integrations.adb.UsbDefaultMode.CHARGING, DeathStreakLine.ScreenFact.STEADY)
            }
            assertEquals("the birth was seen, so the short life counts", 1, DeathStreakLine.shared.streakDeaths())
        } finally {
            RecorderConnection.forceClear(TestDropReason.R)
        }
    }

    @Test
    fun `a mode change resets the Shizuku no-binder streak`() {
        repeat(2) { ShizukuNoBinderStreak.onBindOutcome(ShizukuBind.BindTimedOut, 10_000L) }
        ShizukuCounters.resetForModeChange()
        assertEquals(0, ShizukuNoBinderStreak.count())
    }

    @Test
    fun `the keep-alive tells a death to the streak, and the probe's own retire is not one`() {
        val s = src("services/recording/DaemonKeepAliveService.kt")
        val b = body(s, "onDaemonDiedImmediate")
        val call = b.indexOf("noteDeathForStreak(diedAtMs)")
        assertTrue("onDaemonDiedImmediate calls noteDeathForStreak", call >= 0)
        assertTrue(
            "the call sits behind the OWN_RETIRE_REBINDS exclusion",
            Regex("""!=\s*[\w.]*OWN_RETIRE_REBINDS\)\s*noteDeathForStreak\(diedAtMs\)""").containsMatchIn(b),
        )
        assertTrue(body(s, "noteDeathForStreak").contains("DeathStreakLine.shared.onDeath("))
    }

    @Test
    fun `the recorder's main installs the start-up handler first and marks the start before the loop`() {
        val main = body(src("server/RecorderServer.kt"), "main")
        val selfCheck = main.indexOf("SELF_CHECK_ARG")
        val install = main.indexOf("RecorderStartupLog.install(")
        val trust = main.indexOf("DaemonTrust.read")
        assertTrue("install after the --selfcheck branch and before any state", selfCheck in 0 until install && install < trust)
        val started = main.indexOf("RecorderStartupLog.markStarted()")
        val loop = main.lastIndexOf("Looper.loop()")
        val deliver = main.indexOf("deliverBinderToApp")
        assertTrue("markStarted after delivery, before the loop", deliver in 0 until started && started < loop)
        assertTrue("delivery failure is told as its own stage", main.contains("Stage.DELIVERY"))
    }

    @Test
    fun `the diagnosis runs after the single-flight run, not inside it, `() {
        val backend = src("server/RecorderBackend.kt")
        assertTrue("no BringUpDeadline read inside the diagnosis", !body(backend, "selfCheckAfterNoBinder").contains("BringUpDeadline"))
        val shared = body(backend, "sharedStandaloneRun")
        val runCall = shared.indexOf("adbBringUp.run(")
        val diag = shared.indexOf("selfCheckAfterNoBinder(")
        assertTrue("selfCheckAfterNoBinder is called from sharedStandaloneRun, after the run call", runCall in 0 until diag)
        assertTrue("standaloneRun does not diagnose", !body(backend, "standaloneRun").contains("selfCheckAfterNoBinder("))
    }

    @Test
    fun `the missing-secret exit and the empty-args return each write their own start-up record first`() {
        val main = body(src("server/RecorderServer.kt"), "main")
        val secret = main.indexOf("recordStage(RecorderStartupLog.Stage.SECRET")
        val exit = main.indexOf("exitProcess(MISSING_SECRET_EXIT)")
        assertTrue("the secret record is written before the exit", secret in 0 until exit)
        val args = main.indexOf("recordStage(RecorderStartupLog.Stage.ARGS")
        val emptyReturn = main.indexOf("if (args.isEmpty())")
        assertTrue("the args record is written inside the empty-args branch", emptyReturn in 0 until args && args < main.indexOf("RecorderArgs.parse"))
    }

    @Test
    fun `the self-check line does not claim the secret, argument and delivery steps are fine`() {
        val ok = com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.RecorderLines.SC_OK).render()
        assertTrue(ok, ok.contains("not covered"))
    }

    @Test
    fun `both ring-read sites go through readOrDefer, never readOnce`() {
        val backend = src("server/RecorderBackend.kt")
        assertTrue(body(backend, "selfCheckAfterNoBinder").contains("readOrDefer("))
        assertTrue(body(backend, "ensureShizukuRunning").contains("readOrDefer("))
        assertTrue("no inline read left in the backend", !backend.contains("RecorderStartupTrace.readOnce("))
    }
}
