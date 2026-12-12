/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import com.baba.callvault.R
import com.baba.callvault.services.call.RuleDoubt
import com.baba.callvault.data.health.CallLogEntry
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-019 r4: the serial judge loop has ONE overall budget. Calls not judged within it are UNKNOWN with a logged cause and are counted by the
 * existing retry; the idle app start parks nothing. Fake clock: no wall-clock assertion.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BootUnlockBudgetTest : BootUnlockRunBase() {
    private val calls = (0 until 10).map { LogCall(boot + 10_000 + it * 10_000L, seconds = 5, number = "+1415555010$it") }
    private fun toldText(count: Int) = app.resources.getQuantityString(R.plurals.g07c_notif_missed_text, count, count.toString())
    private fun text() = posted().single().extras.getString("android.text")

    /** Every judgement costs 2 s of the fake clock, like a contacts lookup that runs into its bound. */
    private fun slowHooks(clock: LongArray, budgetMs: Long) = BootUnlockGap.Hooks(
        judgeFor = BootUnlockGap.JudgeFactory { c, p ->
            object : BootUnlockJudge(c, p) {
                override suspend fun judge(call: CallLogEntry): CallVerdict { clock[0] += 2_000L; return CallVerdict.Counted() }
            }
        },
        retryScope = retryScope, wallClock = { now + BootUnlockGap.RETRY_DELAY_MS }, elapsedClock = { elapsed + BootUnlockGap.RETRY_DELAY_MS },
        judgeBudgetMs = budgetMs, judgeClock = { clock[0] },
    )

    @Test fun `calls the budget leaves unjudged are UNKNOWN with the cause logged, and the retry counts them`() {
        val clock = longArrayOf(0L)
        val hooks = slowHooks(clock, budgetMs = 5_000L)
        logOf(*calls.toTypedArray())
        run(hooks)
        // 0 s, 2 s and 4 s are inside the 5 s budget: three calls judged and told; the other seven are not claimed.
        assertEquals(toldText(3), text())
        assertTrue(log(), has(SafeLine.of(WdLines.BG_RULES_UNKNOWN, Arg.count(7), Arg.code(RuleDoubt.JUDGE_OUT_OF_TIME))))
        assertTrue(log(), has(SafeLine.of(WdLines.BG_RETRY_QUEUED, Arg.code(BootUnlockGap.Skip.CALLS_UNKNOWN))))
        assertEquals("the unjudged calls are not marked as seen", 3, observed().size)
        retry(atWallMs = now + BootUnlockGap.RETRY_DELAY_MS, hooks = hooks)
        assertEquals("the retry judges three more of them and adds them to the told total: " + log(), toldText(6), text())
    }

    @Test fun `a budget that covers every call changes nothing`() {
        val clock = longArrayOf(0L)
        logOf(*calls.toTypedArray())
        run(slowHooks(clock, budgetMs = 60_000L))
        assertEquals(toldText(10), text())
        assertTrue(UnlockCountPending.readAll(app).isEmpty())
    }

    @Test fun `an app start with nothing pending parks no coroutine`() {
        BootUnlockGap.scheduleRetry(app, hooks())
        assertTrue("nothing waits", retryScope.coroutineContext[kotlinx.coroutines.Job]!!.children.none { it.isActive })
    }
}
