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
 * BabApps #582 T55 (N5): schema v10 adds `merge_parts.originalOrigin`, so an un-merge gives each part back its own origin. A v9 database
 * with merge parts opens at v10 through [RecordingDatabase.MIGRATION_9_10]; its old rows read the new column as null (LEGACY on restore),
 * and the exported 10.json declares the column as the migration adds it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MergeOriginMigrationTest {
    private val name = "merge-origin-migration-test.db"
    private lateinit var context: Context
    private val schemas = "schemas/com.baba.callvault.data.recordings.db.RecordingDatabase"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(name)
    }

    private fun schema(version: Int) = JSONObject(File("$schemas/$version.json").readText()).getJSONObject("database")

    private fun seedVersion9() {
        val schema = schema(9)
        assertEquals(9, schema.getInt("version"))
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
        db.execSQL(
            "INSERT INTO merge_parts (mergedName, position, partName, frameStart, frameCount, startTimeUs, durationUs, originalLastModified, " +
                "encoderDelayUs, encoderPaddingUs) VALUES ('m.m4a', 1, 'a.m4a', 0, 10, 0, 1000000, 1700000000000, 0, 0)",
        )
        db.version = 9
        db.close()
    }

    @Test
    fun `a v9 merge part opens at v10 with no original origin, and a new part keeps its own`() = runBlocking {
        seedVersion9()
        val db = Room.databaseBuilder(context, RecordingDatabase::class.java, name)
            .addMigrations(*RecordingDatabase.ALL_MIGRATIONS.toTypedArray())
            .allowMainThreadQueries()
            .build()
        val old = db.mergePartDao().partsOf("m.m4a").single()
        assertEquals("a.m4a", old.partName)
        assertNull("a part merged before v10 has no recorded origin", old.originalOrigin)
        db.mergePartDao().insertAll(listOf(old.copy(mergedName = "n.m4a", originalOrigin = RecordingOrigin.FOUND.name)))
        assertEquals(RecordingOrigin.FOUND.name, db.mergePartDao().partsOf("n.m4a").single().originalOrigin)
        db.close()
    }

    @Test
    fun `the exported 10 schema declares originalOrigin as the migration adds it`() {
        val parts = (0 until schema(10).getJSONArray("entities").length())
            .map { schema(10).getJSONArray("entities").getJSONObject(it) }
            .single { it.getString("tableName") == "merge_parts" }
        val fields = parts.getJSONArray("fields")
        val origin = (0 until fields.length()).map { fields.getJSONObject(it) }.single { it.getString("columnName") == "originalOrigin" }
        assertEquals("TEXT", origin.getString("affinity"))
        assertEquals(false, origin.optBoolean("notNull", false)) // Room leaves "notNull" out of a nullable field
        assertEquals(listOf("ALTER TABLE merge_parts ADD COLUMN originalOrigin TEXT"), RecordingDatabase.MIGRATION_9_10_SQL)
    }
}
