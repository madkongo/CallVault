/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.system.updates

import android.app.Application
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.system.updates.UpdateNoProgress.RunVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** BabApps #563 close-out: the one counter of runs without progress, its cap, its migration and its lost writes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateNoProgressTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    /** Preferences whose every commit fails, and which remember nothing. */
    private fun failingPrefs(): SharedPreferences {
        val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, _ ->
            when (method.name) { "commit" -> false; "apply" -> Unit; else -> proxy }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) { "edit" -> editor; "getInt" -> args[1]; "getLong" -> args[1]; else -> null }
        } as SharedPreferences
    }

    /** One run of the job that stalled: WorkManager's own run number is [prior] + [stalledRun], and the wait after it is 30 s times that. */
    private fun backoffMs(prior: Int, stalledRun: Int) = 30_000L * (prior + stalledRun)

    /** Runs a stall that starts after [prior] earlier runs, on a clock that moves by each back-off; returns the stalled run that was given up on and the elapsed ms since the first. */
    private fun stallEnd(prior: Int): Pair<Int, Long> {
        var clock = 1_000_000L
        val counter = UpdateNoProgress(app, prefs = app.getSharedPreferences("stall-$prior", android.content.Context.MODE_PRIVATE), now = { clock })
        counter.reset()
        counter.afterRun(100) // grew from 0
        val first = clock
        var run = 1
        while (true) {
            if (counter.afterRun(100) == RunVerdict.GIVE_UP) return run to (clock - first)
            clock += backoffMs(prior, run)
            run++
        }
    }

    @Test fun `the count alone ends a fresh job at the 70th stalled run, 20 hours in`() {
        val (run, elapsedMs) = stallEnd(prior = 0)

        assertEquals(UpdateNoProgress.MAX_RUNS, run)
        assertEquals("30 * (1 + ... + 69) = 15 * 69 * 70 s", 15L * 69 * 70 * 1000, elapsedMs)
        assertTrue("under a day", elapsedMs < UpdateNoProgress.MAX_STALL_MS)
    }

    @Test fun `a stall that starts after 50 earlier runs ends by time at 24 hours, long before 70 runs`() {
        val (run, elapsedMs) = stallEnd(prior = 50)

        assertTrue("ended at run $run, before the count cap", run < UpdateNoProgress.MAX_RUNS)
        assertEquals("the 42nd stalled run, 30 * 2911 s", 42, run)
        assertTrue("not before 24 h", elapsedMs >= UpdateNoProgress.MAX_STALL_MS)
        assertTrue("and at most one back-off after it", elapsedMs < UpdateNoProgress.MAX_STALL_MS + backoffMs(50, run))
        val without = 30L * (50 * 69 + 69 * 70 / 2) // what the 70-run cap alone would have waited, in seconds
        assertTrue("the old arithmetic said a day, it was $without s", without > 2 * 24 * 3600)
    }

    @Test fun `the time bound is what ends a job once there were 8 or more earlier runs, and the count up to 7`() {
        assertEquals("7 earlier runs: the count binds (the clock ties it)", UpdateNoProgress.MAX_RUNS, stallEnd(prior = 7).first)
        assertTrue("8 earlier runs: the clock binds first", stallEnd(prior = 8).first < UpdateNoProgress.MAX_RUNS)
    }

    @Test fun `a reset clears the time of the stall, so the next stall counts a new day`() {
        var clock = 5_000_000L
        val counter = UpdateNoProgress(app, prefs = app.getSharedPreferences("reset-time", android.content.Context.MODE_PRIVATE), now = { clock })
        counter.reset()
        counter.afterRun(100)
        counter.afterRun(100)
        assertEquals(5_000_000L, counter.stalledSince())

        counter.reset()
        assertEquals(0L, counter.stalledSince())
        clock += 25 * 3600_000L
        counter.afterRun(100) // grew from 0 again
        assertEquals("the first stalled run of the new job is not 25 h old", RunVerdict.RETRY, counter.afterRun(100))
        assertEquals(clock, counter.stalledSince())
    }

    @Test fun `a file that grew clears the time of the stall`() {
        var clock = 1_000L
        val counter = UpdateNoProgress(app, prefs = app.getSharedPreferences("grew-time", android.content.Context.MODE_PRIVATE), now = { clock })
        counter.reset(); counter.afterRun(100); counter.afterRun(100)
        assertEquals(1_000L, counter.stalledSince())

        clock += UpdateNoProgress.MAX_STALL_MS - 1
        assertEquals(RunVerdict.RETRY, counter.afterRun(101))

        assertEquals(0L, counter.stalledSince())
        clock += UpdateNoProgress.MAX_STALL_MS * 2
        assertEquals("a new stall starts its own day", RunVerdict.RETRY, counter.afterRun(101))
    }

    @Test fun `a clock that went back moves the start of the stall to now instead of waiting for it`() {
        var clock = 10_000_000L
        val counter = UpdateNoProgress(app, prefs = app.getSharedPreferences("clock-back", android.content.Context.MODE_PRIVATE), now = { clock })
        counter.reset(); counter.afterRun(100); counter.afterRun(100)

        clock = 1_000L // the clock was set back
        assertEquals(RunVerdict.RETRY, counter.afterRun(100))

        assertEquals(1_000L, counter.stalledSince())
    }

    @Test fun `runs with the same bytes on disk are counted up to the cap`() {
        val counter = UpdateNoProgress(app)
        counter.reset()

        assertEquals("the first run grew the file from 0", RunVerdict.RETRY, counter.afterRun(100))
        repeat(UpdateNoProgress.MAX_RUNS - 1) { assertEquals("stalled run ${it + 1}", RunVerdict.RETRY, counter.afterRun(100)) }

        assertEquals(RunVerdict.GIVE_UP, counter.afterRun(100))
    }

    @Test fun `a file that grew resets the count and a smaller one is no progress`() {
        val counter = UpdateNoProgress(app)
        counter.reset()
        counter.afterRun(50); counter.afterRun(50); counter.afterRun(50)
        assertEquals(2, counter.count())

        assertEquals(RunVerdict.RETRY, counter.afterRun(51))
        assertEquals(0, counter.count())
        assertEquals(RunVerdict.RETRY, counter.afterRun(10)) // the partial was dropped and restarted: no growth
        assertEquals(1, counter.count())
        assertEquals(10L, counter.lastBytes())
    }

    @Test fun `a value left by the old pauses counter is never read and is dropped at the next reset`() {
        app.getSharedPreferences("update_offline_pauses", android.content.Context.MODE_PRIVATE).edit().putInt("count", 74).commit()
        val counter = UpdateNoProgress(app)

        assertEquals("the old value is not this counter's", 0, counter.count())
        assertTrue(counter.reset())

        assertEquals(0, app.getSharedPreferences("update_offline_pauses", android.content.Context.MODE_PRIVATE).getInt("count", 0))
    }

    @Test fun `a lost write of a stalled run ends the job, a lost write of a run that grew does not`() {
        val lost = UpdateNoProgress(app, failingPrefs())

        assertEquals("the file grew from 0: harmless", RunVerdict.RETRY_UNSAVED, lost.afterRun(10))
        assertEquals("nothing grew and the count cannot be kept: it could never be bounded", RunVerdict.WRITE_FAILED, lost.afterRun(0))
        assertFalse(lost.reset())
    }

    @Test fun `the failed-check counter reports a lost write`() {
        assertTrue(UpdateCheckFailures(app).set(3))
        assertEquals(3, UpdateCheckFailures(app).get())
    }
}
