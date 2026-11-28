/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.util.Log
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * N2-063 (BabApps #431): the backfill took 100 rows and then stopped for good, because the follow-up it queued from inside
 * its own run carried the running work's unique name and was dropped. Through the real worker, over real files.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FingerprintBackfillWorkerTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val rows = 250

    @Before
    fun setUp() = runBlocking {
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
        FingerprintBackfill.forgetUnreadableForTest()
        mockkStatic(DocumentFile::class)
        every { DocumentFile.fromSingleUri(any(), any()) } returns mockk<DocumentFile>(relaxed = true).also { every { it.lastModified() } returns 5_000L }
        repeat(rows) {
            val file = File(context.filesDir, "fpw-$it.ogg").apply { writeBytes(ByteArray(300) { b -> (b + it).toByte() }) }
            RecordingCatalog.recordLocal(context, "fpw-$it.ogg", file.toUri(), 300L, 5L, origin = RecordingOrigin.RECORDED)
        }
    }

    @After
    fun tearDown() = runBlocking {
        unmockkAll()
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
    }

    private fun fingerprinted() = runBlocking { RecordingCatalog.all(context).count { it.fingerprint != null } }

    @Test
    fun `one run of the real worker fingerprints every row, not only the first hundred`() = runBlocking {
        TestListenableWorkerBuilder<FingerprintBackfillWorker>(context).build().doWork()

        assertEquals(rows, fingerprinted())
    }

    @Test
    fun `a run out of time queues its follow-up under a second name, which is not dropped`() = runBlocking {
        FingerprintBackfill.runBatches(context, batchSize = 100, budgetMs = 0L)

        assertEquals("only the first batch fit the budget", 100, fingerprinted())
        val states = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(FingerprintBackfill.WORK_NAME + FingerprintBackfill.CONTINUATION_SUFFIX).get().map { it.state }
        assertTrue("the follow-up is queued", states.isNotEmpty() && states.all { it != WorkInfo.State.CANCELLED })
    }
}
