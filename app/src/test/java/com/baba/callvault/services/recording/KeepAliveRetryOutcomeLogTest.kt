/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #423: every outcome of a queued keep-alive start retry reaches the always-on timeline (ran + allowed, ran + refused with
 * the real battery exemption, skipped because the service runs, cancelled because it started, gave up, ran late), through the
 * real worker and the real cancel path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveRetryOutcomeLogTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** A context whose foreground start is refused the way Android refuses a background start. */
    private class RefusingContext(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun startForegroundService(service: Intent?): android.content.ComponentName? =
            throw IllegalStateException("Not allowed to start service Intent: app is in background")
    }

    @Before
    fun setUp() {
        // A stop() sent in an earlier test is never delivered by Robolectric; in the app it always is (#531).
        KeepAliveStop.resetForTest()
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
    }

    private fun timeline(): String = UsbDebuggingEvents.readForReport(context).orEmpty()

    private fun runWorker(ctx: Context, attempt: Int, queuedAtMs: Long? = null): ListenableWorker.Result {
        val data = Data.Builder().putInt(KeepAliveRetry.KEY_ATTEMPT, attempt)
        if (queuedAtMs != null) data.putLong("queued_at_ms", queuedAtMs)
        return TestListenableWorkerBuilder<KeepAliveRetry.KeepAliveRetryWorker>(ctx).setInputData(data.build()).build().doWork()
    }

    @Test
    fun `a retry that ran and was allowed says so`() {
        runWorker(context, 1)
        assertTrue(timeline(), timeline().contains("start retry 1 allowed"))
    }

    @Test
    fun `a retry that ran and was refused says so with the real battery exemption and queues the next`() {
        runWorker(RefusingContext(context), 2)
        val t = timeline()
        assertTrue(t, Regex("start retry 2 refused.*batteryExempt=(true|false|unknown)").containsMatchIn(t))
        assertTrue(t, t.contains("start retry 3 of 5 queued"))
    }

    @Test
    fun `a retry that finds the service running logs that it was skipped`() {
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java)).create()
        try {
            runWorker(context, 1)
        } finally {
            controller.destroy()
        }
        assertTrue(timeline(), timeline().contains("start retry 1 not needed"))
    }

    @Test
    fun `the last refused retry logs that it gave up`() {
        runWorker(RefusingContext(context), KeepAliveRetry.MAX_ATTEMPTS)
        assertTrue(timeline(), timeline().contains("gave up"))
    }

    @Test
    fun `a retry that WorkManager deferred logs how late it ran`() {
        runWorker(context, 1, queuedAtMs = System.currentTimeMillis() - 20 * 60_000L)
        assertTrue(timeline(), Regex("start retry 1 ran 2\\d min after it was queued").containsMatchIn(timeline()))
    }

    @Test
    fun `a retry that ran on time does not claim to be late`() {
        runWorker(context, 1, queuedAtMs = System.currentTimeMillis() - 3 * 60_000L)
        assertTrue(timeline(), !timeline().contains("after it was queued"))
    }

    @Test
    fun `the service reaching the foreground logs that the queued retry was cancelled`() {
        KeepAliveRetry.schedule(context, 1, KeepAliveRetry.Why.START_REFUSED)
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java))
        try {
            controller.create().startCommand(0, 1)
        } finally {
            controller.destroy()
        }
        assertTrue(timeline(), timeline().contains("queued start retry cancelled"))
    }

    @Test
    fun `stopping the keep-alive on purpose logs the cancel only when a retry was queued`() {
        KeepAliveRetry.cancel(context)
        assertEquals(false, timeline().contains("queued start retry cancelled"))
        KeepAliveRetry.schedule(context, 1, KeepAliveRetry.Why.START_REFUSED)
        KeepAliveRetry.cancel(context)
        assertTrue(timeline(), timeline().contains("queued start retry cancelled"))
    }
}
