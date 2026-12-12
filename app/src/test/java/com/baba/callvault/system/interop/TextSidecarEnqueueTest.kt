/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.interop

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.transcripts.TextDeleteTestKit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Review r1 (rf/g11a2): the device clean-up is queued with NO network constraint and only the Drive pass waits for one (MED);
 * a delete REPLACES a pass that is only waiting to retry, and otherwise appends (LOW). Through the real test WorkManager.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TextSidecarEnqueueTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val files = FakeSidecarFiles()
    private val original = TranscriptSidecar.files
    private val wm get() = WorkManager.getInstance(context)

    @Before
    fun setUp() {
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        TextDeleteTestKit.reset(context)
        TranscriptSidecar.files = files
        AppPreferences(context).setRecordingFolderUri("content://tree/rec".toUri())
    }

    @After
    fun tearDown() {
        TranscriptSidecar.files = original
        TextDeleteTestKit.reset(context)
        val prefs = AppPreferences(context)
        prefs.setRecordingFolderUri(null)
        prefs.setDriveFolderUri(null)
        prefs.setStorageTarget(StorageTarget.LOCAL)
    }

    private fun only(name: String): WorkInfo = wm.getWorkInfosForUniqueWork(name).get().single()

    @Test
    fun `with Drive in use the device pass has no network constraint and only the Drive pass waits for one`() {
        val prefs = AppPreferences(context)
        prefs.setDriveFolderUri("content://tree/drive".toUri())
        prefs.setStorageTarget(StorageTarget.BOTH)

        TextSidecarRefresh.enqueue(context, ExistingWorkPolicy.KEEP)

        assertEquals(NetworkType.NOT_REQUIRED, only(TextSidecarRefresh.WORK_NAME).constraints.requiredNetworkType)
        assertEquals(NetworkType.CONNECTED, only(TextSidecarRefresh.DRIVE_WORK_NAME).constraints.requiredNetworkType)
    }

    @Test
    fun `without Drive only the device pass is queued`() {
        TextSidecarRefresh.enqueue(context, ExistingWorkPolicy.KEEP)

        assertEquals(1, wm.getWorkInfosForUniqueWork(TextSidecarRefresh.WORK_NAME).get().size)
        assertEquals(0, wm.getWorkInfosForUniqueWork(TextSidecarRefresh.DRIVE_WORK_NAME).get().size)
    }

    @Test
    fun `a delete replaces a pass that is only waiting to retry, and appends otherwise`() {
        val append = ExistingWorkPolicy.APPEND_OR_REPLACE
        fun info(state: WorkInfo.State, attempts: Int) = WorkInfo(java.util.UUID.randomUUID(), state, emptySet(), runAttemptCount = attempts)

        assertEquals(ExistingWorkPolicy.REPLACE, TextSidecarRefresh.policyFor(listOf(info(WorkInfo.State.ENQUEUED, 1)), append))
        assertEquals("a pass that has not run yet is appended to", append, TextSidecarRefresh.policyFor(listOf(info(WorkInfo.State.ENQUEUED, 0)), append))
        assertEquals("a running pass is never replaced", append, TextSidecarRefresh.policyFor(listOf(info(WorkInfo.State.RUNNING, 2)), append))
        assertEquals(append, TextSidecarRefresh.policyFor(emptyList(), append))
        assertEquals("an unread answer keeps the request", append, TextSidecarRefresh.policyFor(null, append))
        assertEquals("app start keeps a waiting pass", ExistingWorkPolicy.KEEP,
            TextSidecarRefresh.policyFor(listOf(info(WorkInfo.State.ENQUEUED, 3)), ExistingWorkPolicy.KEEP))
    }
}
