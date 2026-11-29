/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.guards.GuardKit
import com.baba.callvault.system.storage.G16dSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-A1 round 2 (L9): the five end-of-call outcome lines of design §2.2 reach the decisions file: each is the argument of a
 * `CallEndLog.decision(` call, found by its text and the call's matching parenthesis (no fixed window). The phone-call service
 * needs a real call and a folder to reach them, so they are pinned in its source; the line builder itself is checked through
 * the real sink.
 */
class OutcomeLinesToDecisionsTest {

    /** The sink call whose parentheses enclose [needle] in [relative]: `CallEndLog.decision` or `CallEndLog.record`. */
    private fun sinkOf(relative: String, needle: String): String {
        val src = G16dSource.text(relative)
        val cl = GuardKit.clean(src)
        val at = src.indexOf(needle).also { assertTrue("$relative has: $needle", it >= 0) }
        val call = Regex("""CallEndLog\.(decision|record)\s*\(""").findAll(cl.masked).lastOrNull { m ->
            m.range.first < at && GuardKit.matching(cl.masked, m.range.last) > at
        }
        return call?.groupValues?.get(1) ?: "none"
    }

    @Test
    fun `the five outcome lines are decisions`() {
        val rfs = "services/recording/RecordingForegroundService.kt"
        listOf(
            rfs to "decision(applicationContext, tooShortLine)",
            rfs to "decision(applicationContext, stubLine)",
            rfs to "decision(applicationContext, verdictLine)",
            rfs to "DecisionLines.PHONE_SELF_MANAGED_DISCARDED",
            "services/recording/WaitingCallSteps.kt" to "DecisionLines.PHONE_WAITING_UNDER_MINIMUM",
        ).forEach { (file, needle) -> assertEquals("$file: $needle", "decision", sinkOf(file, needle)) }
    }

    @Test
    fun `each hoisted decision line is built from its decision template`() {
        val lines = G16dSource.text("services/recording/RecordingForegroundService.kt").lines()
        listOf(
            "val tooShortLine" to "DecisionLines.PHONE_OUTCOME_TOO_SHORT",
            "val stubLine" to "DecisionLines.PHONE_VERDICT_STUB",
            "val verdictLine" to "DecisionLines.PHONE_VERDICT,",
        ).forEach { (local, template) ->
            val declaration = lines.firstOrNull { it.contains(local) }
            assertTrue("$local is declared", declaration != null)
            assertTrue("$local is built from $template: $declaration", declaration!!.contains(template))
        }
    }

    @Test
    fun `the scan pin reads a record call as a record`() {
        assertEquals("record", sinkOf("services/recording/RecordingForegroundService.kt", "CallLines.FGS_NO_FILE"))
    }
}
