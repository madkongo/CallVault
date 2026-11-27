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
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16-B (BabApps #446), the "Migration test" row of design §7, B half: recordings.db v8 opens a v7 file through Room (which validates
 * the migrated schema against the entities) with every row kept, and writes the seed state an upgraded install needs: DONE when the
 * catalog has rows (today's "no-op once rows exist"), NONE when it is empty. The new tables and the two Drive-gone marks work. (The
 * `origin` half of the row is G16-C's v9.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CatalogMetaMigrationTest {
    private val name = "catalog-meta-migration-test.db"
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(name)
    }

    /** The v7 schema, as RecordingDatabase had it before G16-B; [withRow] puts one catalog row in. */
    private fun seedVersion7(withRow: Boolean) {
        val db = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name), null)
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `recordings` (`displayName` TEXT NOT NULL, `localUri` TEXT, `driveUri` TEXT, `localSizeBytes` INTEGER, " +
                "`driveSizeBytes` INTEGER, `lastModified` INTEGER NOT NULL, `durationSeconds` INTEGER, `fingerprint` TEXT, " +
                "`driveNameStale` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`displayName`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `merge_parts` (`mergedName` TEXT NOT NULL, `position` INTEGER NOT NULL, `partName` TEXT NOT NULL, " +
                "`frameStart` INTEGER NOT NULL, `frameCount` INTEGER NOT NULL, `startTimeUs` INTEGER NOT NULL, `durationUs` INTEGER NOT NULL, " +
                "`originalLastModified` INTEGER NOT NULL, `encoderDelayUs` INTEGER NOT NULL, `encoderPaddingUs` INTEGER NOT NULL, " +
                "PRIMARY KEY(`mergedName`, `position`))",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_merge_parts_partName` ON `merge_parts` (`partName`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `pending_user_deletes` (`displayName` TEXT NOT NULL, `createdMs` INTEGER NOT NULL, `copyUris` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`displayName`))")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `sidecar_cache` (`docId` TEXT NOT NULL, `lastModified` INTEGER NOT NULL, `size` INTEGER NOT NULL, " +
                "`starred` INTEGER NOT NULL, `contentKey` TEXT, `tagsHash` INTEGER NOT NULL, PRIMARY KEY(`docId`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `repair_pending` (`originalName` TEXT NOT NULL, `localUri` TEXT NOT NULL, `localSize` INTEGER NOT NULL, " +
                "`foundAt` INTEGER NOT NULL, `attempts` INTEGER NOT NULL, `stops` INTEGER NOT NULL, `callCancels` INTEGER NOT NULL, " +
                "`state` TEXT NOT NULL, `repairId` TEXT, `userAsked` INTEGER NOT NULL, PRIMARY KEY(`originalName`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `repair_superseded` (`originalName` TEXT NOT NULL, `originalLocalUri` TEXT, `originalLocalSize` INTEGER, " +
                "`originalDriveUri` TEXT, `originalDriveSize` INTEGER, `repairedName` TEXT NOT NULL, `repairId` TEXT NOT NULL, " +
                "`confirmed` INTEGER NOT NULL, `at` INTEGER NOT NULL, `partial` INTEGER NOT NULL, PRIMARY KEY(`originalName`))",
        )
        db.execSQL("CREATE TABLE IF NOT EXISTS `repair_scan_state` (`id` INTEGER NOT NULL, `completedAt` INTEGER, `cursor` TEXT, `passHadUnknown` INTEGER NOT NULL, `restarts` INTEGER NOT NULL, `skipped` TEXT NOT NULL, PRIMARY KEY(`id`))")
        if (withRow) {
            db.execSQL("INSERT INTO recordings (displayName, localUri, driveUri, lastModified) VALUES ('a.m4a', 'content://local/a', 'content://drive/a', 1700000000000)")
            db.execSQL("INSERT INTO merge_parts VALUES ('m.m4a', 1, 'p.m4a', 0, 10, 0, 1000, 1, 0, 0)")
        }
        db.version = 7
        db.close()
    }

    private fun open() = Room.databaseBuilder(context, RecordingDatabase::class.java, name)
        .addMigrations(*RecordingDatabase.ALL_MIGRATIONS.toTypedArray())
        .allowMainThreadQueries()
        .build()

    @Test
    fun `a v7 file with rows keeps them and reads seed_state DONE, so an upgrade does not seed again`() = runBlocking {
        seedVersion7(withRow = true)
        val db = open()
        val row = db.recordingDao().findByName("a.m4a")!!
        assertEquals("content://drive/a", row.driveUri)
        assertNull(row.driveGoneFirstAt)
        assertNull(row.driveGoneAt)
        assertEquals(1, db.mergePartDao().partsOf("m.m4a").size)
        assertEquals("DONE", db.catalogMetaDao().value("seed_state"))
        db.close()
    }

    @Test
    fun `an empty v7 catalog reads seed_state NONE`() = runBlocking {
        seedVersion7(withRow = false)
        val db = open()
        assertEquals("NONE", db.catalogMetaDao().value("seed_state"))
        db.close()
    }

    @Test
    fun `the back-off table and the Drive-gone marks round-trip`() = runBlocking {
        seedVersion7(withRow = true)
        val db = open()
        val b = db.driveCheckBackoffDao()
        b.upsert(DriveCheckBackoffEntry("a.m4a", "PRESENCE", 3, 99L))
        b.upsert(DriveCheckBackoffEntry("gone.m4a", "PRESENCE", 1, 0L))
        assertEquals(1, b.waitingCount("PRESENCE", 50L))
        assertEquals("a name no longer catalogued is pruned", 1, b.pruneUncatalogued("PRESENCE"))
        assertEquals(listOf("a.m4a"), b.all("PRESENCE").map { it.displayName })
        val dao = db.recordingDao()
        assertEquals(1, dao.setDriveGoneFirstAt("a.m4a", "content://drive/a", 5L))
        assertEquals("only the first is kept", 0, dao.setDriveGoneFirstAt("a.m4a", "content://drive/a", 6L))
        assertEquals("pinned to the reference that was judged", 0, dao.dropDriveAsGone("a.m4a", "content://drive/other", 7L))
        assertEquals(1, dao.dropDriveAsGone("a.m4a", "content://drive/a", 7L))
        val row = dao.findByName("a.m4a")!!
        assertNull(row.driveUri)
        assertEquals(5L, row.driveGoneFirstAt)
        assertEquals(7L, row.driveGoneAt)
        assertEquals("content://local/a", row.localUri)
        db.close()
    }
}
