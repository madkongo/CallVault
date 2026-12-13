/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #579 round 3, T1 and T5: a call that starts while the judge is in its slow phase, or has judged another app's pair final, is
 * recorded within 1.5 s, because new call audio is the signal and not the slow timer. The real detector, a fake host, a fake clock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipJudgeStartLatencyTest : VoipJudgeRigBase() {

    private val tenMinutesMs = 600_000L
    private val startBudgetMs = 1_500L

    private fun sitInSlowPhase(live: () -> String?) {
        host(live = live)
        startDetector()
        players(1); recordings(10)
        run(tenMinutesMs, stepMs = 500)
        assertFalse(log(), detected())
        assertTrue("the candidate is in its slow phase and keeps judging: $lookups\n${log()}", lookups in 8..14)
        assertTrue(log(), log().contains("not started yet"))
    }

    @Test
    fun `T1 i, the only call-voice player is replaced by another one, count unchanged, and the call starts within 1500 ms after ten minutes of waiting`() {
        var live = lineRecordingOnly
        sitInSlowPhase { live }
        live = lineLive
        players(2)
        val took = run(5_000, stepMs = 100) { detected() }
        assertTrue(log(), detected())
        assertTrue("started $took ms after the new player (limit $startBudgetMs)\n${diag()}", took <= startBudgetMs)
    }

    @Test
    fun `T1 ii, a second call-voice player starts while the first plays, and the call starts within 1500 ms after ten minutes of waiting`() {
        var live = lineRecordingOnly
        sitInSlowPhase { live }
        live = lineLive
        players(1, 2)
        val took = run(5_000, stepMs = 100) { detected() }
        assertTrue(log(), detected())
        assertTrue("started $took ms after the second player (limit $startBudgetMs)\n${diag()}", took <= startBudgetMs)
    }

    @Test
    fun `a notification player that appears next to the call does not count as new call audio`() {
        sitInSlowPhase { lineRecordingOnly }
        val before = lookups
        players(1, withNotification = true)
        run(5_000, stepMs = 100)
        players(1)
        run(5_000, stepMs = 100)
        assertEquals("no judge ran for a player that is not call voice: $lookups", before, lookups)
    }

    @Test
    fun `T5 a, another app's pair is final, then a calling app adds its own player and session, and the call starts within 1500 ms`() {
        var live = otherLive
        host(live = { live })
        startDetector()
        players(1); recordings(10)
        run(30_000, stepMs = 250)
        assertTrue("the pair of the other app was judged final: ${log()}", log().contains("allowList=no match"))
        val judgedFinal = lookups
        run(60_000, stepMs = 500)
        assertEquals("a final candidate costs nothing while its audio stays as it is", judgedFinal, lookups)
        live = bothLive
        players(1, 2); recordings(10, 11)
        val took = run(5_000, stepMs = 100) { detected() }
        assertTrue(log(), detected())
        assertTrue("started $took ms after the new audio (limit $startBudgetMs)\n${diag()}", took <= startBudgetMs)
        assertTrue("the re-opening is said: ${log()}", log().contains("judged final, but new call audio appeared"))
    }

    @Test
    fun `T5 b, with the pull budget spent the call starts at the next token, not later than 30 s, and the deferral is said`() {
        var live = otherLive
        host(live = { live })
        startDetector()
        players(1); recordings(10)
        run(30_000, stepMs = 250)
        VoipJudgeHistory.state = VoipJudgeHistory.state.copy(bucket = VoipJudgeSignal.Bucket(creditMs = 0L, atMs = now()))
        live = bothLive
        players(1, 2); recordings(10, 11)
        val took = run(40_000, stepMs = 250) { detected() }
        assertTrue(log(), detected())
        assertTrue("not before the token ($took ms)", took >= 28_000L)
        assertTrue("at the token, at most 30 s and a step ($took ms)\n${diag()}", took <= 31_500L)
        assertTrue("the deferral is in the always-on log:\n${log()}", log().contains("pull budget is spent"))
    }
}
