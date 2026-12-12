/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fix round, review C116: native has closed the recording's pipe by the time a clean-stop drain returns, so the pipe's owner
 * must hear it BEFORE anything that can throw (reading the stats, logging); otherwise the outer finally closes the same
 * descriptor number a second time. The native call cannot run in a unit test, so this guards the order in the source.
 */
class HandoffReceiverOrderGuardTest {

    private val source: String = listOf(
        File("src/main/java/com/baba/callvault/services/recording/handoff/HandoffReceiver.kt"),
        File("app/src/main/java/com/baba/callvault/services/recording/handoff/HandoffReceiver.kt"),
    ).first { it.isFile }.readText()

    @Test
    fun the_pipe_owner_hears_about_a_clean_native_close_before_the_stats_are_read() {
        val loop = source.indexOf("private fun drainAndRebuild")
        assertTrue(loop > 0)
        val told = source.indexOf(".nativeClosedIt()", loop)
        val stats = source.indexOf("DrainStats.read(stats)")
        assertTrue("nativeClosedIt call must exist", told > 0)
        assertTrue("stats read must exist", stats > 0)
        assertTrue("nativeClosedIt (at $told) must come before the stats read (at $stats)", told < stats)
    }

    @Test
    fun every_terminal_branch_of_the_drain_loop_goes_through_the_call_end_check() {
        val start = source.indexOf("private fun drainAndRebuild")
        val end = source.indexOf("internal fun captureEndedForGood")
        assertTrue(start > 0 && end > start)
        val loop = source.substring(start, end)
        val direct = Regex("""captureEndedForGood\(""").findAll(loop).count()
        assertTrue("$direct direct captureEndedForGood call(s) skip the hang-up check", direct == 0)
    }
}
