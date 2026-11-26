/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.recordings.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * recordings.db v4 to v5 (BabApps #431): the pending user deletes, the sidecar cache and the stale-Drive-name flag are
 * added and every existing row keeps everything, including its merge manifest and fingerprint.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserDataMigrationTest {

    private val name = "user-data-migration-test.db"
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(name)
    }

    private fun seedVersion4() {
        val db = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name), null)
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `recordings` (`displayName` TEXT NOT NULL, `localUri` TEXT, `driveUri` TEXT, " +
                "`localSizeBytes` INTEGER, `driveSizeBytes` INTEGER, `lastModified` INTEGER NOT NULL, `durationSeconds` INTEGER, " +
                "`fingerprint` TEXT, PRIMARY KEY(`displayName`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `merge_parts` (`mergedName` TEXT NOT NULL, `position` INTEGER NOT NULL, `partName` TEXT NOT NULL, " +
                "`frameStart` INTEGER NOT NULL, `frameCount` INTEGER NOT NULL, `startTimeUs` INTEGER NOT NULL, `durationUs` INTEGER NOT NULL, " +
                "`originalLastModified` INTEGER NOT NULL, `encoderDelayUs` INTEGER NOT NULL, `encoderPaddingUs` INTEGER NOT NULL, " +
                "PRIMARY KEY(`mergedName`, `position`))"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_merge_parts_partName` ON `merge_parts` (`partName`)")
        db.execSQL("INSERT INTO recordings VALUES ('a.ogg', 'content://l/a', 'content://d/a', 10, 10, 1700000000000, 30, 'v1:10:1:abc')")
        db.execSQL("INSERT INTO merge_parts VALUES ('m.ogg', 1, 'a.ogg', 0, 5, 0, 1000000, 1700000000000, 0, 0)")
        db.version = 4
        db.close()
    }

    @Test
    fun `a v4 file reaches v5 with its rows, a false stale flag and the new tables usable`() = runBlocking {
        seedVersion4()

        val db = Room.databaseBuilder(context, RecordingDatabase::class.java, name)
            .addMigrations(*RecordingDatabase.ALL_MIGRATIONS.toTypedArray())
            .allowMainThreadQueries()
            .build()

        val row = db.recordingDao().findByName("a.ogg")!!
        assertEquals("content://d/a", row.driveUri)
        assertEquals("v1:10:1:abc", row.fingerprint)
        assertFalse(row.driveNameStale)
        assertEquals(1, db.mergePartDao().partsOf("m.ogg").size)
        db.pendingUserDeleteDao().insertAll(listOf(PendingUserDeleteEntry("x.ogg", 1L)))
        assertEquals(listOf("x.ogg"), db.pendingUserDeleteDao().names())
        db.sidecarCacheDao().upsertAll(listOf(SidecarCacheEntry("doc1", 1L, 2L, true, "k", 3)))
        assertEquals(1, db.sidecarCacheDao().all().size)
        db.close()
    }
}
