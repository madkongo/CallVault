/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * N2-144 (BabApps #431): the retention sweep drifted later every day, because WorkManager dates each period from the END
 * of the last run and nothing put it back. The check is the sync sweep's, now shared ([PeriodicReanchor]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RetentionReanchorTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val hour = 3
    private val minute = 30

    @Before
    fun setUp() {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
        AppPreferences(context).apply { setRetentionLocalDays(7); setRetentionDriveDays(0); setRetentionTimeHour(hour); setRetentionTimeMinute(minute) }
    }

    private fun state() = WorkManager.getInstance(context).getWorkInfosForUniqueWork(RetentionScheduler.WORK_NAME).get().single()

    @Test
    fun `a drifted waiting sweep is put back on the chosen time`() {
        // Enqueued 20 hours past the chosen time's next occurrence: the drift a few weeks of late starts produce.
        val anchor = RetentionScheduler.nextDailyDelayMillis(hour, minute)
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            RetentionScheduler.WORK_NAME, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<RetentionSweepWorker>(24, TimeUnit.HOURS).setInitialDelay(anchor + TimeUnit.HOURS.toMillis(20), TimeUnit.MILLISECONDS).build(),
        ).result.get()
        val before = state().nextScheduleTimeMillis

        val line = RetentionScheduler.reanchorNow(context, hour, minute)

        assertNotNull("it was put back", line)
        val after = state().nextScheduleTimeMillis
        assertTrue("and the next run is now the chosen time, not 20 hours later", before - after > TimeUnit.HOURS.toMillis(19))
        assertTrue(kotlin.math.abs(after - (System.currentTimeMillis() + RetentionScheduler.nextDailyDelayMillis(hour, minute))) < PeriodicReanchor.DRIFT_TOLERANCE_MS)
    }

    @Test
    fun `a sweep on its chosen time is left alone`() {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            RetentionScheduler.WORK_NAME, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<RetentionSweepWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(RetentionScheduler.nextDailyDelayMillis(hour, minute), TimeUnit.MILLISECONDS).build(),
        ).result.get()

        assertNull(RetentionScheduler.reanchorNow(context, hour, minute))
    }

    @Test
    fun `a sweep that is running, in backoff or already due is never moved`() {
        val now = 1_000_000_000L
        val anchor = now + 3_600_000L
        val later = anchor + 5 * 3_600_000L

        assertFalse("running", PeriodicReanchor.needsReanchor(WorkInfo.State.RUNNING, 0, later, anchor, now))
        assertFalse("in backoff after a failure", PeriodicReanchor.needsReanchor(WorkInfo.State.ENQUEUED, 2, later, anchor, now))
        assertFalse("already due", PeriodicReanchor.needsReanchor(WorkInfo.State.ENQUEUED, 0, now - 1, anchor, now))
        assertFalse("no date", PeriodicReanchor.needsReanchor(WorkInfo.State.ENQUEUED, 0, Long.MAX_VALUE, anchor, now))
        assertFalse("within the tolerance", PeriodicReanchor.needsReanchor(WorkInfo.State.ENQUEUED, 0, anchor + 5 * 60_000L, anchor, now))
        assertTrue("plainly drifted", PeriodicReanchor.needsReanchor(WorkInfo.State.ENQUEUED, 0, later, anchor, now))
        assertEquals(10 * 60_000L, PeriodicReanchor.DRIFT_TOLERANCE_MS)
    }
}
