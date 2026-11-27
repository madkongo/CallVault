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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G10-A, #190: migration v14 is additive, matches Room's schema, and an upgrade from v13 keeps every row. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VerifyPendingMigrationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir = "schemas/com.baba.callvault.data.transcripts.db.TranscriptDatabase"

    private fun schema(version: Int) = JSONObject(File("$dir/$version.json").readText()).getJSONObject("database")

    @Test
    fun `the v13 to v14 migration creates exactly the table schema 14 declares`() {
        val entities = schema(14).getJSONArray("entities")
        val declared = (0 until entities.length()).map { entities.getJSONObject(it) }
            .single { it.getString("tableName") == "verify_pending" }
            .getString("createSql").replace("\${TABLE_NAME}", "verify_pending")

        assertEquals(listOf(declared), TranscriptDatabase.MIGRATION_13_14_SQL)
    }

    @Test
    fun `the schema constant matches the annotation`() {
        val src = File("src/main/java/com/baba/callvault/data/transcripts/db/TranscriptDatabase.kt").readText()
        val annotated = Regex("""version\s*=\s*(\d+),""").find(src)!!.groupValues[1].toInt()

        assertEquals(annotated, TranscriptDatabase.SCHEMA_VERSION)
    }

    @Test
    fun `an upgrade from v13 keeps every row and validates against Room`() = runBlocking {
        val name = "upgrade-13-14.db"
        context.deleteDatabase(name)
        val file = context.getDatabasePath(name).apply { parentFile?.mkdirs() }
        // A real v13 database, built from the exported schema 13 exactly as Room created it on users' phones.
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val v13 = schema(13)
            val entities = v13.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                db.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", e.getString("tableName")))
                e.optJSONArray("contentSyncTriggers")?.let { t -> for (j in 0 until t.length()) db.execSQL(t.getString(j)) }
                e.optJSONArray("indices")?.let { idx ->
                    for (j in 0 until idx.length()) db.execSQL(idx.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", e.getString("tableName")))
                }
            }
            val setup = v13.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.execSQL("INSERT INTO transcripts (displayName, state, modelId, language, updatedAt, errorMessage) VALUES ('a.ogg', '${TranscriptState.DONE.key}', 'm', 'he', 7, NULL)")
            db.execSQL("INSERT INTO transcript_segments (displayName, startMs, endMs, text) VALUES ('a.ogg', 0, 1000, 'שלום')")
            db.version = 13
        }

        val room = Room.databaseBuilder(context, TranscriptDatabase::class.java, name)
            .addMigrations(*TranscriptDatabase.MIGRATIONS).allowMainThreadQueries().build()
        try {
            val row = room.transcriptDao().findTranscript("a.ogg")!!
            assertEquals(TranscriptState.DONE, row.state)
            assertEquals(listOf("שלום"), room.transcriptDao().segmentsFor("a.ogg").map { it.text })
            room.verifyPendingDao().insert(VerifyPendingEntry("a.ogg", 42L, 7L, 0L))
            assertEquals(1, room.verifyPendingDao().all().size)
            assertTrue(room.openHelper.readableDatabase.version == TranscriptDatabase.SCHEMA_VERSION)
        } finally {
            room.close()
            context.deleteDatabase(name)
        }
    }
}
