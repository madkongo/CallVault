/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.database.Cursor
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.services.call.RuleDoubt
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * N2-019 r2 MEDIUM-1: no UNKNOWN outcome is final and silent. A count that could not be finished is tried once more at the next start of the
 * app, over the same window, whatever Home's sweep did in between (a not-ready sweep moves its own window to now). The second failure is final
 * and says so in the always-on log with its cause.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BootUnlockRetryTest : BootUnlockRunBase() {
    private val call = LogCall(boot + 10_000, number = "+14155550102")
    private fun toldText(count: Int) = app.resources.getQuantityString(R.plurals.g07c_notif_missed_text, count, count.toString())
    private fun queued(why: BootUnlockGap.Skip) = has(SafeLine.of(WdLines.BG_RETRY_QUEUED, Arg.code(why)))
    private fun final(why: BootUnlockGap.Skip) = has(SafeLine.of(WdLines.BG_RETRY_FINAL, Arg.code(why)))
    private fun failingLog(queries: AtomicInteger = AtomicInteger()) = logOf { queries.incrementAndGet(); throw IllegalStateException("provider died") }

    @Test fun `a log that could not be read is counted at the next start, after a not-ready Home sweep moved its own window`() {
        failingLog()
        run()
        assertTrue(posted().isEmpty())
        assertTrue(log(), queued(BootUnlockGap.Skip.CALL_LOG_FAILED))
        // Home opened while not ready: its window start moves to now, so its own sweep can never judge the call.
        SetupHealthStore(app).observationWindowStart(isReady = false, nowMillis = now + 30_000)
        logOf(call)
        retry()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
        assertEquals(listOf(endOf(call)), observed())
    }

    @Test fun `a count that is told is not tried again`() {
        val queries = AtomicInteger()
        logOf(call)
        run()
        logOf { queries.incrementAndGet(); null }
        retry()
        assertEquals("a finished count leaves nothing to retry", 0, queries.get())
        assertEquals(1, posted().size)
    }

    @Test fun `a second failure is final, says so with its reason, and is not tried a third time`() {
        val queries = AtomicInteger()
        failingLog(queries)
        run()
        retry()
        assertTrue(log(), final(BootUnlockGap.Skip.CALL_LOG_FAILED))
        val after = queries.get()
        retry()
        assertEquals("a third try is never made", after, queries.get())
        assertTrue(posted().isEmpty())
    }

    @Test fun `a notice that could not be shown is tried once more, and marks the calls only when it is shown`() {
        logOf(call)
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        run()
        assertTrue(observed().isEmpty())
        assertTrue(log(), queued(BootUnlockGap.Skip.POST_NOTIFICATIONS_DENIED))
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        retry()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
        assertEquals(listOf(endOf(call)), observed())
    }

    @Test fun `a call whose judge threw is tried once more with the same window`() {
        logOf(call)
        var failing = true
        val flaky = BootUnlockGap.JudgeFactory { c, p ->
            object : BootUnlockJudge(c, p) {
                override suspend fun judge(call: com.baba.callvault.data.health.CallLogEntry): CallVerdict =
                    if (failing) CallVerdict.Unknown(RuleDoubt.JUDGE_FAILED, IllegalStateException("judge died")) else super.judge(call)
            }
        }
        runBlocking { BootUnlockGap.run(app, nowWallMs = now, nowElapsedMs = elapsed, hooks = hooks(flaky)) }
        assertTrue(posted().isEmpty())
        assertTrue(log(), has(SafeLine.of(WdLines.BG_RULES_UNKNOWN, Arg.count(1), Arg.code(RuleDoubt.JUDGE_FAILED))))
        assertTrue(log(), queued(BootUnlockGap.Skip.CALLS_UNKNOWN))
        failing = false
        runBlocking { BootUnlockGap.retryPending(app, now + 60_000L, hooks(flaky, atWallMs = now + 60_000L)) }
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
    }

    @Test fun `a retry never tells a call twice, even when newer calls pushed the first try's marks out of the ring`() {
        val a = LogCall(boot + 10_000, number = "+14155550102")
        // More than the matching tolerance (90 s) between the two ends, so the ring can tell them apart.
        val b = LogCall(boot + 300_000, number = "+14155550103")
        logOf(a, b)
        var failB = true
        val judgeB = BootUnlockGap.JudgeFactory { c, p ->
            object : BootUnlockJudge(c, p) {
                override suspend fun judge(call: com.baba.callvault.data.health.CallLogEntry): CallVerdict =
                    if (failB && call.startedAt == b.at) CallVerdict.Unknown(RuleDoubt.JUDGE_FAILED, IllegalStateException("judge died")) else super.judge(call)
            }
        }
        runBlocking { BootUnlockGap.run(app, nowWallMs = boot + 600_000L, nowElapsedMs = 600_000L, hooks = hooks(judgeB)) }
        assertEquals("A is told at the first try", toldText(1), posted().single().extras.getString("android.text"))
        // More than a ring of newer calls end before the retry: the marks of the first try are gone.
        val store = SetupHealthStore(app)
        repeat(SetupHealthStore.RING_SIZE + 5) { store.observeCall(boot + 700_000L + it * 100_000L) }
        assertTrue("A's mark left the ring", !observed().contains(endOf(a)))
        failB = false
        runBlocking { BootUnlockGap.retryPending(app, boot + 660_000L, hooks(judgeB, atWallMs = boot + 660_000L)) }
        assertEquals("A once and B once, never A twice", toldText(2), posted().single().extras.getString("android.text"))
    }

    @Test fun `a retry tells a missed call that ends within 90 s of a call a rule skipped at the first try`() {
        com.baba.callvault.data.AppPreferences(app).setIgnoreAnonymousIncomingEnabled(true)
        // S: withheld number, skipped by ignore-anonymous (marked as seen at once). M: a real missed call whose end is 50 s from S's end.
        val s = LogCall(boot + 10_000, presentation = android.provider.CallLog.Calls.PRESENTATION_RESTRICTED)
        val m = LogCall(boot + 60_000, number = "+14155550103")
        logOf(s, m)
        var failM = true
        val judge = BootUnlockGap.JudgeFactory { c, p ->
            object : BootUnlockJudge(c, p) {
                override suspend fun judge(call: com.baba.callvault.data.health.CallLogEntry): CallVerdict =
                    if (failM && call.startedAt == m.at) CallVerdict.Unknown(RuleDoubt.JUDGE_FAILED, IllegalStateException("judge died")) else super.judge(call)
            }
        }
        run(hooks(judge))
        assertTrue(posted().isEmpty())
        failM = false
        retry(atWallMs = now + 60_000L, hooks = hooks(judge, atWallMs = now + 60_000L))
        assertEquals("M is told, not hidden by S's mark", toldText(1), posted().single().extras.getString("android.text"))
    }

    @Test fun `a pending count older than its age bound is dropped with a line, not read`() {
        val queries = AtomicInteger()
        failingLog(queries)
        run()
        val before = queries.get()
        retry(atWallMs = now + BootUnlockGap.RETRY_MAX_AGE_MS + 1)
        assertEquals(before, queries.get())
        assertTrue(log(), has(SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(BootUnlockGap.Skip.RETRY_EXPIRED))))
    }

    @Test fun `a retry judges by the settings of the retry - recording off claims nothing and ends the retry`() {
        failingLog()
        run()
        AppPreferences(app).setAutoRecordIncomingEnabled(false)
        AppPreferences(app).setAutoRecordOutgoingEnabled(false)
        logOf(call)
        retry()
        assertTrue(posted().isEmpty())
        assertTrue(observed().isEmpty())
        assertTrue(log(), has(SafeLine.of(WdLines.BG_NOTICE_SKIPPED, Arg.code(BootUnlockGap.Skip.NOTHING_EXPECTED))))
    }

    @Test fun `nothing pending means nothing is read and nothing is said`() {
        val queries = AtomicInteger()
        logOf { queries.incrementAndGet(); null }
        val before = log()
        retry()
        assertEquals(0, queries.get())
        assertEquals(before, log())
    }

    @Test fun `a window with no failure leaves no retry behind`() {
        logOf(call)
        run()
        assertFalse(log(), log().contains(WdLines.BG_RETRY_QUEUED.text.substringBefore("{}")))
    }

    // ---- N2-019 r3: when the retry runs, and in which order ----------------------------------------------------------------------------

    @Test fun `a count that failed is retried by itself in the running process after the delay, with no new process start`() {
        failingLog()
        run()
        assertTrue(log(), queued(BootUnlockGap.Skip.CALL_LOG_FAILED))
        assertTrue(posted().isEmpty())
        logOf(call)
        retryScope.testScheduler.advanceTimeBy(BootUnlockGap.RETRY_DELAY_MS - 1)
        assertTrue("not before the delay", posted().isEmpty())
        retryScope.testScheduler.advanceTimeBy(2)
        awaitRetries()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
        assertEquals(listOf(endOf(call)), observed())
    }

    @Test fun `a count that finished schedules no retry`() {
        logOf(call)
        run()
        retryScope.testScheduler.advanceTimeBy(BootUnlockGap.RETRY_DELAY_MS * 2)
        awaitRetries()
        assertEquals(1, posted().size)
        assertFalse(log(), log().contains("tried a second time"))
    }

    @Test fun `scheduled at the start of the app, a retry waits for the delay and then finishes an older window`() {
        failingLog()
        run()
        retryScope.testScheduler.advanceTimeBy(BootUnlockGap.RETRY_DELAY_MS + 1)
        awaitRetries()
        // The process died before the in-process retry; the new process schedules its own.
        val before = UnlockCountPending.readAll(app)
        assertTrue(before.isEmpty() || before.single().attempt >= 2)
        UnlockCountPending.keep(app, UnlockCountPending.Window(boot, now, attempt = 1))
        logOf(call)
        BootUnlockGap.scheduleRetry(app, hooks())
        assertTrue(posted().isEmpty())
        retryScope.testScheduler.advanceTimeBy(BootUnlockGap.RETRY_DELAY_MS + 1)
        awaitRetries()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
    }

    @Test fun `a fresh count goes first and never waits behind, or overwrites, the retry of an older window`() {
        val olderBoot = boot - 100_000_000L
        UnlockCountPending.keep(app, UnlockCountPending.Window(olderBoot, olderBoot + 120_000L, attempt = 1))
        val afters = mutableListOf<String>()
        logOf { args ->
            afters += args!![0]
            android.database.MatrixCursor(arrayOf("date", "duration", "type", "name", "_id", "number", "presentation"))
        }
        run()
        assertEquals("only the fresh window was read", listOf((boot + BootUnlockGap.EDGE_MARGIN_MS - 1).toString()), afters)
        assertEquals("the older window is still waiting, untouched", listOf(olderBoot), UnlockCountPending.readAll(app).map { it.bootWallMs })
        retry()
        assertEquals("then the older one is read", (olderBoot + BootUnlockGap.EDGE_MARGIN_MS - 1).toString(), afters.last())
        assertEquals(2, afters.size)
        assertTrue(UnlockCountPending.readAll(app).isEmpty())
    }

    @Test fun `a window pushed out by newer ones is said, never dropped unsaid`() {
        repeat(UnlockCountPending.MAX_KEPT + 1) { i ->
            val b = boot - (i + 1) * 1_000_000L
            UnlockCountPending.keep(app, UnlockCountPending.Window(b, b + 120_000L, attempt = 1))
        }
        assertEquals(UnlockCountPending.MAX_KEPT, UnlockCountPending.readAll(app).size)
    }
}
