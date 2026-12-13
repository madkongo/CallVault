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

    @Test fun `the cap ends a job inside a day of linear back-off`() {
        val n = UpdateNoProgress.MAX_RUNS
        val waitedSeconds = (1..n).sumOf { 30L * it }

        assertEquals("15 * n * (n + 1)", 15L * n * (n + 1), waitedSeconds)
        assertTrue("$waitedSeconds s is under 24 h", waitedSeconds < 24 * 3600)
        assertTrue("and most of the day, not a few hours", waitedSeconds > 18 * 3600)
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
