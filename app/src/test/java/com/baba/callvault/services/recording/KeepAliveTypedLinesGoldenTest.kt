/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.KeptSwitchOutcome
import com.baba.callvault.server.KeptSwitchReport
import com.baba.callvault.server.KeptSwitchResult
import com.baba.callvault.server.WifiJoinEvent
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #484 R3: the keep-alive, heal and Wi-Fi join lines keep their bytes when they become typed lines. Each expected text is the
 * OLD line written out literally (never produced by the code under test); the Wi-Fi approval table is also compared with the recorder's
 * own [KeptSwitchReport] for every outcome, so the two cannot drift apart.
 */
class KeepAliveTypedLinesGoldenTest {

    private fun text(line: SafeLine) = line.render()

    @Test
    fun `the keep-alive start refusal reads as it did`() {
        assertEquals("keep-alive start refused: IllegalStateException batteryExempt=unknown", text(KeepAliveStartLog.line(IllegalStateException("x"), null)))
        assertEquals("keep-alive start refused: SecurityException batteryExempt=true", text(KeepAliveStartLog.line(SecurityException("x"), true)))
    }

    @Test
    fun `the retry chain lines read as they did`() {
        val why = KeepAliveRetry.Why.START_REFUSED_AGAIN.arg()
        assertEquals(
            "keep-alive: start retry 2 of 5 queued in 3 min (start refused again)",
            text(SafeLine.of(KeepAliveLines.KR_QUEUED, Arg.seq(2), Arg.count(5), KeepAliveArgs.count(180_000 / 60_000), why)),
        )
        assertEquals(
            "keep-alive: gave up starting after 5 retries (start refused again); not retrying any more",
            text(SafeLine.of(KeepAliveLines.KR_GAVE_UP, Arg.count(5), why)),
        )
        assertEquals(
            "keep-alive: start retry 1 of 5; start retry 1 ran 9 min after it was queued (planned 3 min): the system deferred it",
            text(SafeLine.of(KeepAliveLines.KR_ATTEMPT_LATE, Arg.seq(1), Arg.count(5), Arg.seq(1), KeepAliveArgs.count(9), KeepAliveArgs.count(3))),
        )
    }

    @Test
    fun `the down notice lines read as they did`() {
        val posted = SafeLine.of(KeepAliveLines.DN_POSTED_UNKNOWNS, Arg.code(KeepAliveDownNotice.Trigger.GAVE_UP), Arg.flag(false), Arg.list(
            listOf(Arg.line(SafeLine.of(KeepAliveLines.DN_UNK_SETUP)), Arg.line(SafeLine.of(KeepAliveLines.DN_UNK_ALARM, Arg.cls(SecurityException::class)))),
            com.baba.callvault.utils.safelog.ListSep.SPACE,
        ))
        assertEquals("keepalive-down notice: posted trigger=gave-up exempt=false setup=unknown backupAlarm=not-armed(SecurityException)", text(posted))
    }

    @Test
    fun `the heavy lock holder reads as the lock wrote it`() {
        assertEquals("post-start work on main", text(HeavyLockHolderText.line("post-start work on main")))
        assertEquals("unknown holder", text(HeavyLockHolderText.line(null)))
        assertEquals("another holder", text(HeavyLockHolderText.line("somebody else on main")))
    }

    @Test
    fun `every Wi-Fi approval outcome reads as the recorder's own report, and parses back`() {
        for (outcome in KeptSwitchOutcome.entries) {
            val answer = KeptSwitchResult(outcome, bssidKey = "k", maskedBssid = "", restoreMs = 1234L)
            val (warn, typed) = KeptSwitchLines.describe(answer)
            val (oldWarn, oldText) = KeptSwitchReport.describe(answer)
            assertEquals(outcome.name, oldText, text(typed))
            assertEquals(outcome.name, oldWarn, warn)
            val parsed = KeptSwitchLines.parse(oldText)
            assertNotNull("${outcome.name} must parse", parsed)
            assertEquals(outcome.name, oldText, text(parsed!!))
        }
    }

    @Test
    fun `an access point is never printed, only its salted key`() {
        val masked = "**:**:**:**:ee:ff"
        val answer = KeptSwitchResult(KeptSwitchOutcome.ALREADY_TRUSTED_BY_ANDROID, bssidKey = "k", maskedBssid = masked, restoreMs = -1L)
        val fromAnswer = text(KeptSwitchLines.describe(answer).second)
        val fromText = text(KeptSwitchLines.parse(KeptSwitchReport.describe(answer).second)!!)
        assertTrue(fromAnswer, !fromAnswer.contains("ee:ff") && !fromAnswer.contains("**"))
        assertEquals(fromAnswer, fromText)
    }

    @Test
    fun `the recorder's watch notes parse and anything else is not mistaken for one`() {
        val notes = listOf(
            "stopped watching Wi-Fi joins in the recorder",
            "still watching Wi-Fi joins in the recorder (armed again; one registration)",
            "watching Wi-Fi joins in the recorder (pid 4242)",
            "Wi-Fi network available (net 101); checking its access point in 4 s",
            "Wi-Fi network available (net 101); checking its access point in 4 s (3 more Wi-Fi joins since the last line)",
            "skipped: could not confirm with the app that approving is still wanted (app not reachable, or no answer); nothing approved",
        )
        for (n in notes) assertEquals(n, text(KeptSwitchLines.parse(n)!!))
        assertNull(KeptSwitchLines.parse("watching Wi-Fi joins in the recorder (pid 4242x)"))
        assertNull(KeptSwitchLines.parse("Dana's phone joined"))
        val late = WifiJoinEvents.lineFor(WifiJoinEvent(1_000_000_000_000L, false, "stopped watching Wi-Fi joins in the recorder"), 1_000_000_200_000L)
        assertTrue(text(late), Regex("Wi-Fi approval \\(Shizuku\\): stopped watching Wi-Fi joins in the recorder \\(in the recorder at \\d\\d:\\d\\d:\\d\\d\\)").matches(text(late)))
    }
}
