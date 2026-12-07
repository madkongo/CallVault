/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #421: a queued start retry must not wake the app for a keep-alive that is already running. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveRetryCancelledByStartTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        // A stop() sent in an earlier test is never delivered by Robolectric; in the app it always is (#531).
        KeepAliveStop.resetForTest()
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
    }

    private fun states(): List<WorkInfo.State> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork("keep-alive-retry").get().map { it.state }

    @Test
    fun `the service reaching the foreground cancels the queued retry`() {
        KeepAliveRetry.schedule(context, 1, KeepAliveRetry.Why.START_REFUSED)
        assertEquals(listOf(WorkInfo.State.ENQUEUED), states())
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java))
        try {
            controller.create().startCommand(0, 1)
            assertEquals(listOf(WorkInfo.State.CANCELLED), states())
        } finally {
            controller.destroy() // isRunning is a process-wide flag: leave it as found
        }
    }

    @Test
    fun `a start that finds the service already running cancels the queued retry`() {
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java)).create()
        try {
            KeepAliveRetry.schedule(context, 1, KeepAliveRetry.Why.START_REFUSED)
            DaemonKeepAliveService.start(context)
            assertEquals(listOf(WorkInfo.State.CANCELLED), states())
        } finally {
            controller.destroy()
        }
    }
}
