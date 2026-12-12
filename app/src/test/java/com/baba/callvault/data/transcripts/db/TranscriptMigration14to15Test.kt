/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G11-A2 §8 `TranscriptMigration14to15Test` (the design's `TranscriptMigration13to14Test`, renumbered: v14 is G10-A's, so G11-A2
 * takes v15, brief correction 2): "a v14 database with rows migrates; the new tables are empty; the schema matches the export."
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptMigration14to15Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir = "schemas/com.baba.callvault.data.transcripts.db.TranscriptDatabase"

    private fun schema(version: Int) = JSONObject(File("$dir/$version.json").readText()).getJSONObject("database")

    /** Every statement schema [version] declares for [table]: the CREATE TABLE, then its indices, in the export's order. */
    private fun declared(version: Int, table: String): List<String> {
        val entities = schema(version).getJSONArray("entities")
        val e = (0 until entities.length()).map { entities.getJSONObject(it) }.single { it.getString("tableName") == table }
        val create = e.getString("createSql").replace("\${TABLE_NAME}", table)
        val idx = e.optJSONArray("indices")
        val indices = if (idx == null) emptyList() else (0 until idx.length()).map { idx.getJSONObject(it).getString("createSql").replace("\${TABLE_NAME}", table) }
        return listOf(create) + indices
    }

    @Test
    fun `the v14 to v15 migration is exactly the SQL schema 15 declares, index name included`() {
        assertEquals(declared(15, "text_delete_stamps") + declared(15, "sidecar_dirty") + declared(15, "user_deleted_text"), TranscriptDatabase.MIGRATION_14_15_SQL)
        assertTrue(TranscriptDatabase.MIGRATION_14_15_SQL.any { "`index_text_delete_stamps_displayName_kind`" in it })
    }

    @Test
    fun `an upgrade from v14 keeps every row, the new tables start empty, and Room validates the schema`() = runBlocking {
        val name = "upgrade-14-15.db"
        context.deleteDatabase(name)
        val file = context.getDatabasePath(name).apply { parentFile?.mkdirs() }
        // A real v14 database, built from the exported schema 14 exactly as Room created it on users' phones.
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val v14 = schema(14)
            val entities = v14.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                db.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", e.getString("tableName")))
                e.optJSONArray("contentSyncTriggers")?.let { t -> for (j in 0 until t.length()) db.execSQL(t.getString(j)) }
                e.optJSONArray("indices")?.let { idx ->
                    for (j in 0 until idx.length()) db.execSQL(idx.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", e.getString("tableName")))
                }
            }
            val setup = v14.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.execSQL("INSERT INTO transcripts (displayName, state, modelId, language, updatedAt, errorMessage) VALUES ('a.ogg', '${TranscriptState.DONE.key}', 'm', 'he', 7, NULL)")
            db.execSQL("INSERT INTO transcript_segments (displayName, startMs, endMs, text) VALUES ('a.ogg', 0, 1000, 'שלום')")
            db.execSQL("INSERT INTO verify_pending (displayName, runId, updatedAt, requestSeq) VALUES ('a.ogg', 3, 7, 0)")
            db.version = 14
        }

        // Room's open validates every table against the v15 entities: a wrong column, type or index name throws here.
        val room = Room.databaseBuilder(context, TranscriptDatabase::class.java, name)
            .addMigrations(*TranscriptDatabase.MIGRATIONS).allowMainThreadQueries().build()
        try {
            assertEquals(TranscriptState.DONE, room.transcriptDao().findTranscript("a.ogg")!!.state)
            assertEquals(listOf("שלום"), room.transcriptDao().segmentsFor("a.ogg").map { it.text })
            assertEquals(1, room.verifyPendingDao().all().size)
            val marks = room.textDeleteDao()
            assertNull("the stamps start empty", marks.maxId())
            assertEquals("no mark starts dirty", 0, marks.dirtyCount())
            assertTrue("no transcript starts marked as deleted by the user (#475)", marks.allUserDeleted().isEmpty())
            assertTrue(room.openHelper.readableDatabase.version == TranscriptDatabase.SCHEMA_VERSION)
            assertTrue("v15 is a floor, never a ceiling", TranscriptDatabase.SCHEMA_VERSION >= 15)
        } finally {
            room.close()
            context.deleteDatabase(name)
        }
    }
}
