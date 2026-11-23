/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Audit #7: the two parts of an app call cut by a phone call are joined once, after the call, from the catalog alone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppCallPartsMergeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    // 2026-11-06 10:00:00 +02:00 = 08:00:00 UTC.
    private val partA = "20261106_100000.000+0200_voip-WhatsApp_Dana.ogg"
    private val phone = "20261106_101000.000+0200_in_0501234567.ogg"
    private val partB = "20261106_101505.000+0200_voip-WhatsApp_Dana.ogg"
    private val dayStart = 1_793_952_000_000L // 2026-11-06 08:00:00 UTC

    private val merges = mutableListOf<Pair<String, String>>()

    @Before
    fun setUp() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName) }
        context.getSharedPreferences("cv_app_call_parts_merge", Context.MODE_PRIVATE).edit().clear().commit()
        merges.clear()
        AppCallPartsMerge.merger = { _, first, then ->
            merges += first to then
            MergeService.Outcome.Merged(first, 2)
        }
        AppCallPartsMerge.nowMs = { dayStart + 30 * 60_000L }
        AppCallPartsMerge.isBusy = { false }
    }

    @After
    fun tearDown() {
        AppCallPartsMerge.merger = { c, a, b -> MergeService.merge(c, a, listOf(b)) }
        AppCallPartsMerge.nowMs = { System.currentTimeMillis() }
        AppCallPartsMerge.isBusy = { false }
    }

    private suspend fun catalogue(name: String, seconds: Long) {
        RecordingCatalog.recordLocal(context, name, "content://dev/$name".toUri(), 1_000L, 1L)
        RecordingCatalog.setDuration(context, name, seconds)
    }

    private suspend fun seedInterruptedCall() {
        catalogue(partA, 600)   // 10:00 - 10:10
        catalogue(phone, 300)   // 10:10 - 10:15
        catalogue(partB, 600)   // 10:15:05 - 10:25:05
    }

    @Test
    fun `the two parts around a phone call are joined, in order, once`() = runBlocking {
        seedInterruptedCall()

        val first = AppCallPartsMerge.run(context)
        val second = AppCallPartsMerge.run(context)

        assertEquals(1, first)
        assertEquals(listOf(partA to partB), merges)
        assertEquals("already tried: never twice", 0, second)
    }

    @Test
    fun `no phone call in the gap means no merge`() = runBlocking {
        catalogue(partA, 600)
        catalogue(partB, 600)

        assertEquals(0, AppCallPartsMerge.run(context))
        assertTrue(merges.isEmpty())
    }

    @Test
    fun `a part still waiting for its keep-or-delete answer is left alone`() = runBlocking {
        seedInterruptedCall()
        AfterCallDecisions.hold(context, partB, "content://dev/$partB".toUri(), "audio/ogg", isVoip = true)

        assertEquals(0, AppCallPartsMerge.run(context))
        assertTrue(merges.isEmpty())
    }

    @Test
    fun `a failed merge is not retried on every run`() = runBlocking {
        seedInterruptedCall()
        AppCallPartsMerge.merger = { _, first, then ->
            merges += first to then
            MergeService.Outcome.Failed("could not join")
        }

        AppCallPartsMerge.run(context)
        AppCallPartsMerge.run(context)

        assertEquals(1, merges.size)
    }

    @Test
    fun `while a call is going nothing is merged`() = runBlocking {
        seedInterruptedCall()
        AppCallPartsMerge.isBusy = { true }

        assertEquals(0, AppCallPartsMerge.run(context))
        assertTrue(merges.isEmpty())
    }

    @Test
    fun `recording an app call schedules the check, any other recording does not`() {
        AppCallPartsMerge.scheduleIfAppCall(context, phone)
        assertTrue(WorkManager.getInstance(context).getWorkInfosForUniqueWork(AppCallPartsMerge.WORK_NAME).get().isEmpty())

        AppCallPartsMerge.scheduleIfAppCall(context, partB)

        val states = WorkManager.getInstance(context).getWorkInfosForUniqueWork(AppCallPartsMerge.WORK_NAME).get().map { it.state }
        assertEquals(listOf(WorkInfo.State.ENQUEUED), states)
    }
}
