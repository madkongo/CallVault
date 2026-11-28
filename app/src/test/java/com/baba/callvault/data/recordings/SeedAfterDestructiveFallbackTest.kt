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
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16 §3.3 (H3, BabApps #446), `SeedAfterDestructiveFallbackTest`: the seed state lives in recordings.db, so whatever recreates the
 * database also forgets the seed. A file Room cannot migrate (here a newer version, as a downgrade leaves) is recreated by the app's own
 * builder (the destructive fallback); `catalog_meta` goes with it, so the next decision seeds again. "Count 0 and DONE after a recreate"
 * is impossible by construction.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SeedAfterDestructiveFallbackTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
    }

    @Test
    fun `a destructive fallback drops catalog_meta, so the next list load seeds again`() = runBlocking {
        val file = "seed-fallback-test.db"
        context.deleteDatabase(file)
        val before = RecordingDatabase.build(context, file)
        before.recordingDao().upsert(RecordingEntry("a.ogg", localUri = "content://dev/a", lastModified = 1L, origin = RecordingOrigin.RECORDED))
        before.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY, "DONE", 1L))
        assertEquals(CatalogSeed.Decision.NOTHING, CatalogSeed.decide(before) {})
        before.close()
        // What a downgrade (or any schema Room cannot migrate) leaves: a file at a version this build has no path from.
        SQLiteDatabase.openDatabase(context.getDatabasePath(file).path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = 99 }

        val after = RecordingDatabase.build(context, file)
        var enqueued = 0
        val decision = CatalogSeed.decide(after) { enqueued++ }

        assertEquals("the recreate emptied the catalog", 0, after.recordingDao().count())
        assertEquals(CatalogSeed.Decision.SEED, decision)
        assertEquals(1, enqueued)
        assertEquals(CatalogSeed.State.STARTED, CatalogSeed.stateOf(after))
        after.close()
        context.deleteDatabase(file)
        Unit
    }

}
