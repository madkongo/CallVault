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
import org.json.JSONObject
import java.io.File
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

    /**
     * The v7 database built from Room's own exported schema (app/schemas/.../7.json: every table's createSql, its indices and the
     * room_master_table setup), not hand-written SQL, so a drift between the two cannot pass unnoticed (round 2, L7). [withRow] puts one
     * catalog row and one merge manifest in.
     */
    private fun seedVersion7(withRow: Boolean) {
        val schema = JSONObject(File("schemas/com.baba.callvault.data.recordings.db.RecordingDatabase/7.json").readText()).getJSONObject("database")
        assertEquals(7, schema.getInt("version"))
        val db = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name), null)
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val e = entities.getJSONObject(i)
            val table = e.getString("tableName")
            db.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
            val indices = e.optJSONArray("indices") ?: continue
            for (j in 0 until indices.length()) db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
        }
        val setup = schema.getJSONArray("setupQueries")
        for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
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
