/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason

import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A row whose file cannot be read still counts toward the per-run cap, and a run that hit the cap asks for another. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FingerprintBackfillTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before
    fun setUp() = runBlocking {
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
        FingerprintBackfill.forgetUnreadableForTest()
        repeat(3) { RecordingCatalog.recordLocal(context, "bf-$it.ogg", "content://nowhere/bf-$it".toUri(), 900L, 5L, origin = RecordingOrigin.RECORDED) }
    }

    @Test
    fun `unreadable rows count toward the cap and the run asks for another`() = runBlocking {
        val progress = FingerprintBackfill.run(context, limit = 2)

        assertEquals(0, progress.taken)
        assertEquals(2, progress.attempted)
        val states = WorkManager.getInstance(context).getWorkInfosForUniqueWork(FingerprintBackfill.WORK_NAME).get().map { it.state }
        assertTrue("another run is queued", WorkInfo.State.ENQUEUED in states)
    }

    @Test
    fun `a row that could not be read is not tried again in the same process, so the rest get their turn`() = runBlocking {
        FingerprintBackfill.run(context, limit = 2)
        val second = FingerprintBackfill.run(context, limit = 2)

        assertEquals("only the third row was left to try", 1, second.attempted)
    }
}
