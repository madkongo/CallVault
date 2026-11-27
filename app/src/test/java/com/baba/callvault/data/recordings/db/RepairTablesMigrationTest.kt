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
 * G02-E2: recordings.db v7 adds the repair queue of 2.5.1 originals (`repair_pending`), the superseded mark (`repair_superseded`)
 * and the scan's state (`repair_scan_state`). A v6 file opens through Room (which validates the migrated schema against the
 * entities) with every catalog row, merge manifest and pending delete kept, and empty repair tables that work.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RepairTablesMigrationTest {
    private val name = "repair-migration-test.db"
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(name)
    }

    /** The v6 schema, as RecordingDatabase had it before G02-E2, with one row in each table. */
    private fun seedVersion6() {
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
        db.execSQL("INSERT INTO recordings (displayName, localUri, lastModified) VALUES ('a.m4a', 'content://local/a', 1700000000000)")
        db.execSQL("INSERT INTO merge_parts VALUES ('m.m4a', 1, 'p.m4a', 0, 10, 0, 1000, 1, 0, 0)")
        db.execSQL("INSERT INTO pending_user_deletes VALUES ('d.m4a', 5, '')")
        db.version = 6
        db.close()
    }

    private fun open() = Room.databaseBuilder(context, RecordingDatabase::class.java, name)
        .addMigrations(*RecordingDatabase.ALL_MIGRATIONS.toTypedArray())
        .allowMainThreadQueries()
        .build()

    @Test
    fun `a v6 file keeps every row and gets working, empty repair tables`() = runBlocking {
        seedVersion6()
        val db = open()
        assertEquals(listOf("a.m4a"), db.recordingDao().getAll().map { it.displayName })
        assertEquals(1, db.mergePartDao().partsOf("m.m4a").size)
        assertEquals(listOf("d.m4a"), db.pendingUserDeleteDao().names())
        val dao = db.repairDao()
        assertEquals(emptyList<RepairPendingEntry>(), dao.allPending())
        assertEquals(emptyList<RepairSupersededEntry>(), dao.allSuperseded())
        assertNull(dao.scanCompletedAt())
        db.close()
    }

    @Test
    fun `the repair tables round-trip their rows, and a second insert of a queued name keeps the first`() = runBlocking {
        seedVersion6()
        val db = open()
        val dao = db.repairDao()
        val e = RepairPendingEntry("a.m4a", "content://local/a", 4096L, foundAt = 7L, userAsked = true)
        dao.insertPendingIfAbsent(e)
        dao.insertPendingIfAbsent(e.copy(localSize = 1L, attempts = 2))
        assertEquals(e, dao.findPending("a.m4a"))
        val s = RepairSupersededEntry("a.m4a", "content://local/a", 4096L, "content://drive/a", 4096L, "a (repaired).m4a", "id1", at = 9L, partial = true)
        dao.upsertSuperseded(s)
        dao.upsertSuperseded(s) // a resume writes it again
        assertEquals(listOf(s), dao.allSuperseded())
        assertEquals(1, dao.confirm("a.m4a"))
        assertEquals(true, dao.findSuperseded("a.m4a")?.confirmed)
        dao.setScanState(RepairScanStateEntry(cursor = "m.m4a", passHadUnknown = true, restarts = 2, skipped = "timeout\tx.m4a"))
        assertEquals(2, dao.scanState()?.restarts)
        assertEquals("timeout\tx.m4a", dao.scanState()?.skipped)
        assertNull(dao.scanCompletedAt())
        assertEquals("m.m4a", dao.scanState()?.cursor)
        dao.setScanState(RepairScanStateEntry(completedAt = 11L))
        assertEquals(11L, dao.scanCompletedAt())
        db.close()
    }
}
