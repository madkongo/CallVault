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
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G16-C (BabApps #446), the "Migration test" row of design §7, C half: a v8 file, built from Room's own exported 8.json, opens at v9
 * through Room (which validates the migrated schema, default values included, against the entities) with every row kept and LEGACY,
 * no first sighting, and an empty `drive_catchup`. Room's exported default for `origin` is the migration's SQL default (L7).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OriginMigrationTest {
    private val name = "origin-migration-test.db"
    private lateinit var context: Context
    private val schemas = "schemas/com.baba.callvault.data.recordings.db.RecordingDatabase"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(name)
    }

    private fun schema(version: Int) = JSONObject(File("$schemas/$version.json").readText()).getJSONObject("database")

    private fun seedVersion8() {
        val schema = schema(8)
        assertEquals(8, schema.getInt("version"))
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
        db.execSQL("INSERT INTO recordings (displayName, localUri, driveUri, lastModified, driveNameStale) VALUES ('a.m4a', 'content://local/a', 'content://drive/a', 1700000000000, 0)")
        db.version = 8
        db.close()
    }

    @Test
    fun `a v8 row opens at v9 as LEGACY with no sighting, and the catch-up table works`() = runBlocking {
        seedVersion8()
        val db = Room.databaseBuilder(context, RecordingDatabase::class.java, name)
            .addMigrations(*RecordingDatabase.ALL_MIGRATIONS.toTypedArray())
            .allowMainThreadQueries()
            .build()
        val row = db.recordingDao().findByName("a.m4a")!!
        assertEquals(RecordingOrigin.LEGACY, row.origin)
        assertNull(row.driveSeenEqualAt)
        assertEquals("content://drive/a", row.driveUri)
        val c = db.driveCatchUpDao()
        c.upsert(DriveCatchUpEntry("a.m4a", attempts = 1, nextAt = 5L, notifiedEpisode = 0L))
        assertEquals(1, c.claimNotice("a.m4a", 9L))
        assertEquals("one notice per episode", 0, c.claimNotice("a.m4a", 10L))
        assertEquals("a row whose name has a Drive copy is pruned", 1, c.pruneFinished())
        db.close()
    }

    @Test
    fun `Room's exported default for origin is the migration's SQL default`() {
        val recordings = (0 until schema(9).getJSONArray("entities").length())
            .map { schema(9).getJSONArray("entities").getJSONObject(it) }
            .single { it.getString("tableName") == "recordings" }
        val fields = recordings.getJSONArray("fields")
        val origin = (0 until fields.length()).map { fields.getJSONObject(it) }.single { it.getString("columnName") == "origin" }
        assertEquals("'LEGACY'", origin.getString("defaultValue"))
        assertEquals(true, origin.getBoolean("notNull"))
        val sql = RecordingDatabase.MIGRATION_8_9_SQL.single { it.contains("ADD COLUMN origin") }
        assertEquals("ALTER TABLE recordings ADD COLUMN origin TEXT NOT NULL DEFAULT 'LEGACY'", sql)
    }
}
