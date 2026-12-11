/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #423 (design §2.2): the late note of a start retry subtracts the delay that was actually queued, carried in the
 * work's input, not the RETRY_DELAY_MS constant, so a later change of delayForAttempt cannot make the line wrong.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveRetryLateNoteTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        java.io.File(context.filesDir, "usb_debugging_events.txt").delete()
    }

    private fun timeline(): String = UsbDebuggingEvents.readForReport(context).orEmpty()

    private fun run(queuedAgoMs: Long, delayMs: Long?) {
        val data = Data.Builder().putInt(KeepAliveRetry.KEY_ATTEMPT, 1).putLong(KeepAliveRetry.KEY_QUEUED_AT, System.currentTimeMillis() - queuedAgoMs)
        if (delayMs != null) data.putLong(KeepAliveRetry.KEY_DELAY_MS, delayMs)
        TestListenableWorkerBuilder<KeepAliveRetry.KeepAliveRetryWorker>(context).setInputData(data.build()).build().doWork()
    }

    @Test
    fun `a retry queued with a longer delay that ran on time is not called late`() {
        run(queuedAgoMs = 11 * 60_000L, delayMs = 10 * 60_000L)
        assertFalse(timeline(), timeline().contains("after it was queued"))
    }

    @Test
    fun `the late note quotes the delay that was really planned`() {
        run(queuedAgoMs = 30 * 60_000L, delayMs = 10 * 60_000L)
        assertTrue(timeline(), timeline().contains("ran 30 min after it was queued (planned 10 min)"))
    }

    @Test
    fun `a retry without the stored delay falls back to the constant`() {
        run(queuedAgoMs = 20 * 60_000L, delayMs = null)
        assertTrue(timeline(), timeline().contains("(planned 3 min)"))
    }

    @Test
    fun `schedule stores the delay it queued in the work input`() {
        KeepAliveRetry.schedule(context, 1, KeepAliveRetry.Why.START_REFUSED)
        val info = WorkManager.getInstance(context).getWorkInfosForUniqueWork("keep-alive-retry").get().single()
        // The input is not exposed on WorkInfo; the queued spec is read back from the database through the test driver.
        val spec = androidx.work.impl.WorkManagerImpl.getInstance(context).workDatabase.workSpecDao().getWorkSpec(info.id.toString())
        assertEquals(KeepAliveRetry.RETRY_DELAY_MS, spec!!.input.getLong(KeepAliveRetry.KEY_DELAY_MS, -1L))
    }
}
