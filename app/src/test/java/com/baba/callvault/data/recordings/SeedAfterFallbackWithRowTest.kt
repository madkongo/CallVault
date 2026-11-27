/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.recordings.db.CatalogMetaEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16 §3.3 T9 (r3 N7, BabApps #446), `SeedAfterFallbackWithRowTest`: after a recreate, a call is recorded (one `recordLocal`) BEFORE the
 * first list load; the count is then > 0 with no meta row, and the list load (the real [RecordingsRepository.listRecordings]) still
 * seeds. The recreate itself is pinned by SeedAfterDestructiveFallbackTest; here its result (no rows, no meta row) is set directly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SeedAfterFallbackWithRowTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
    }

    /** The recorded row and the seed state go, so the next test class in this JVM starts from an empty catalog. */
    @After
    fun tearDown(): Unit = runBlocking {
        val db = RecordingDatabase.get(context)
        db.recordingDao().getAll().forEach { db.recordingDao().deleteByName(it.displayName) }
        listOf(CatalogSeed.KEY, CatalogSeed.KEY_ATTEMPTED, CatalogSeed.KEY_GAVE_UP, CatalogSeed.KEY_TRIES).forEach { db.catalogMetaDao().delete(it) }
        CatalogSeed.resetForTest()
    }

    @Test
    fun `a call recorded before the first list load does not stop the seed`() = runBlocking {
        val db = RecordingDatabase.get(context)
        // The state a recreate leaves: no rows and no meta row.
        db.recordingDao().getAll().forEach { db.recordingDao().deleteByName(it.displayName) }
        db.catalogMetaDao().delete(CatalogSeed.KEY)
        RecordingCatalog.recordLocal(context, "20260101_101010.000+0200_in_0501111111.ogg", "content://dev/x".toUri(), 100L, 5L, origin = RecordingOrigin.RECORDED)

        RecordingsRepository.listRecordings(context)

        // STARTED, or already DONE when the test WorkManager ran the enqueued seed at once (no folders here, so it finishes).
        val state = CatalogSeed.stateOf(db)
        assertTrue("seeded: $state", state == CatalogSeed.State.STARTED || state == CatalogSeed.State.DONE)
        assertTrue(WorkManager.getInstance(context).getWorkInfosForUniqueWork(CatalogSeedWorker.WORK_NAME).get().isNotEmpty())
    }
}
