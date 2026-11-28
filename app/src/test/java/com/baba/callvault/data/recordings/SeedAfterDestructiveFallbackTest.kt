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
import com.baba.callvault.data.DataSetAside
import com.baba.callvault.data.SchemaGuard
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
 * database also forgets the seed. "Count 0 and DONE after a recreate" is impossible by construction.
 *
 * Retargeted by G17-C (N2-047, design W3-G17 §5.2 "G16 retargets the test"): the destructive fallback is gone, so a newer file is
 * no longer recreated by the builder (RecordingDatabaseDowngradeTest pins that it is KEPT). The app's own recreate is now the user's
 * "Put this data aside and start a new library" (DataSetAside, a rename), which must forget the seed in the same way. Same assertions.
 *
 * The class name is historical (G17-C r2 L9): there is no destructive fallback any more; the recreate it proves is the user's
 * set-aside. The name is kept so the G16 design rows that cite it still find it.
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
    fun `a set-aside takes catalog_meta with the old file, so the next list load seeds again`() = runBlocking {
        val before = RecordingDatabase.build(context, "recordings.db")
        before.recordingDao().upsert(RecordingEntry("a.ogg", localUri = "content://dev/a", lastModified = 1L, origin = RecordingOrigin.RECORDED))
        before.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY, "DONE", 1L))
        assertEquals(CatalogSeed.Decision.NOTHING, CatalogSeed.decide(before) {})
        before.close()
        // What a downgrade leaves: a file this build cannot read. The user puts it aside.
        SQLiteDatabase.openDatabase(context.getDatabasePath("recordings.db").path, null, SQLiteDatabase.OPEN_READWRITE)
            .use { it.version = RecordingDatabase.SCHEMA_VERSION + 1 }
        assertTrue(DataSetAside.setAside(context, SchemaGuard.Db.RECORDINGS) is DataSetAside.Outcome.Done)

        val after = RecordingDatabase.get(context)
        var enqueued = 0
        val decision = CatalogSeed.decide(after) { enqueued++ }

        assertEquals("the recreate emptied the catalog", 0, after.recordingDao().count())
        assertEquals(CatalogSeed.Decision.SEED, decision)
        assertEquals(1, enqueued)
        assertEquals(CatalogSeed.State.STARTED, CatalogSeed.stateOf(after))
        Unit
    }

}
