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
import com.baba.callvault.data.trash.RoomTrashStore
import com.baba.callvault.data.trash.TrashKey
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #539 Phase 0: transcripts.db v15 -> v16 adds `trash_entries` and `trash_text` only. A v15 database with rows migrates, the new
 * tables start empty, Room validates the schema, the SQL is exactly what schema 16 declares, and the trash store round-trips.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptMigration15to16Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir = "schemas/com.baba.callvault.data.transcripts.db.TranscriptDatabase"

    private fun schema(version: Int) = JSONObject(File("$dir/$version.json").readText()).getJSONObject("database")

    private fun declared(version: Int, table: String): List<String> {
        val entities = schema(version).getJSONArray("entities")
        val e = (0 until entities.length()).map { entities.getJSONObject(it) }.single { it.getString("tableName") == table }
        val create = e.getString("createSql").replace("\${TABLE_NAME}", table)
        val idx = e.optJSONArray("indices")
        val indices = if (idx == null) emptyList() else (0 until idx.length()).map { idx.getJSONObject(it).getString("createSql").replace("\${TABLE_NAME}", table) }
        return listOf(create) + indices
    }

    private fun tableNames(version: Int): Set<String> {
        val entities = schema(version).getJSONArray("entities")
        return (0 until entities.length()).map { entities.getJSONObject(it).getString("tableName") }.toSet()
    }

    @Test
    fun `the v15 to v16 migration is exactly the SQL schema 16 declares`() {
        assertEquals(declared(16, "trash_entries") + declared(16, "trash_text"), TranscriptDatabase.MIGRATION_15_16_SQL)
    }

    @Test
    fun `v16 only adds the two trash tables`() {
        assertEquals(setOf("trash_entries", "trash_text"), tableNames(16) - tableNames(15))
        assertTrue("no table is dropped", (tableNames(15) - tableNames(16)).isEmpty())
        assertTrue("every statement only creates", TranscriptDatabase.MIGRATION_15_16_SQL.all { it.startsWith("CREATE TABLE IF NOT EXISTS") })
    }

    @Test
    fun `an upgrade from v15 keeps every row, the trash starts empty, and the store round-trips`() = runBlocking {
        val name = "upgrade-15-16.db"
        context.deleteDatabase(name)
        val file = context.getDatabasePath(name).apply { parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val v15 = schema(15)
            val entities = v15.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                db.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", e.getString("tableName")))
                e.optJSONArray("contentSyncTriggers")?.let { t -> for (j in 0 until t.length()) db.execSQL(t.getString(j)) }
                e.optJSONArray("indices")?.let { idx ->
                    for (j in 0 until idx.length()) db.execSQL(idx.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", e.getString("tableName")))
                }
            }
            val setup = v15.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.execSQL("INSERT INTO transcripts (displayName, state, modelId, language, updatedAt, errorMessage) VALUES ('a.ogg', '${TranscriptState.DONE.key}', 'm', 'he', 7, NULL)")
            db.execSQL("INSERT INTO transcript_segments (displayName, startMs, endMs, text) VALUES ('a.ogg', 0, 1000, 'שלום')")
            db.execSQL("INSERT INTO user_deleted_text (displayName, deletedAt) VALUES ('b.ogg', 5)")
            db.version = 15
        }

        val room = Room.databaseBuilder(context, TranscriptDatabase::class.java, name)
            .addMigrations(*TranscriptDatabase.MIGRATIONS).allowMainThreadQueries().build()
        try {
            assertEquals(TranscriptState.DONE, room.transcriptDao().findTranscript("a.ogg")!!.state)
            assertEquals(listOf("שלום"), room.transcriptDao().segmentsFor("a.ogg").map { it.text })
            assertEquals(listOf("b.ogg"), room.textDeleteDao().allUserDeleted())
            assertEquals(16, room.openHelper.readableDatabase.version)
            assertEquals(TranscriptDatabase.SCHEMA_VERSION, room.openHelper.readableDatabase.version)

            val dao = room.trashDao()
            assertTrue(dao.all().isEmpty())
            assertEquals(TrashTotals(0, 0), dao.totals())

            val store = RoomTrashStore(room)
            val day = TrashEntry.DAY_MS
            val rec = entry("c.ogg", TrashKind.RECORDING, trashedAt = 0, keepDays = 30, hides = true, bytes = 100)
            val text = entry("c.ogg", TrashKind.TRANSCRIPT, trashedAt = 5 * day, keepDays = 7, hides = false, bytes = 0)
            store.put(rec)
            store.put(text)
            dao.putText(TrashTextEntry("c.ogg", TrashKind.TRANSCRIPT, "{}", 5 * day))

            assertEquals("one name holds a recording and a text entry at once", 2, store.entriesFor("c.ogg").size)
            store.put(text.copy(trashedAt = 6 * day))
            assertEquals("a second entry of one name and kind is kept, never replacing the first", 2, dao.entriesOf("c.ogg", TrashKind.TRANSCRIPT).size)
            assertTrue(store.remove(TrashKey("c.ogg", TrashKind.TRANSCRIPT, 6 * day)))
            assertEquals(listOf("c.ogg"), dao.hiddenNames())
            assertEquals(listOf("c.ogg"), dao.observeHiddenNames().first())
            assertEquals(TrashTotals(2, 100), store.totals())
            assertEquals("nothing due before its keep time", 0, store.dueAt(12 * day - 1).size)
            assertEquals(listOf(TrashKind.TRANSCRIPT), store.dueAt(12 * day).map { it.kind })
            assertEquals("oldest first", listOf(TrashKind.RECORDING, TrashKind.TRANSCRIPT), store.dueAt(30 * day).map { it.kind })
            assertEquals(listOf(rec), store.oldestWithPhoneCopy())

            assertTrue(store.setState(TrashKey("c.ogg", TrashKind.RECORDING, 0L), TrashState.EMPTYING, 9))
            assertEquals(TrashState.EMPTYING, store.find(TrashKey("c.ogg", TrashKind.RECORDING, 0L))!!.state)
            assertFalse("a missing entry reports false", store.setState(TrashKey("gone.ogg", TrashKind.RECORDING, 0L), TrashState.IN_TRASH, 9))

            assertTrue(store.remove(TrashKey("c.ogg", TrashKind.TRANSCRIPT, 5 * day)))
            assertNull("removing a text entry takes its payload", dao.text("c.ogg", TrashKind.TRANSCRIPT, 5 * day))
            assertFalse(store.remove(TrashKey("c.ogg", TrashKind.TRANSCRIPT, 5 * day)))
        } finally {
            room.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `unknown keys from a newer build never read as something that acts`() {
        assertEquals(TrashState.UNRECOGNISED, TrashState.fromKey("from_the_future"))
        assertEquals(TrashKind.RECORDING, TrashKind.fromKey("from_the_future"))
        assertEquals(LocalPlacement.MARKED, LocalPlacement.fromKey("from_the_future"))
    }

    private fun entry(name: String, kind: TrashKind, trashedAt: Long, keepDays: Int, hides: Boolean, bytes: Long) = TrashEntry(
        displayName = name, kind = kind, state = TrashState.IN_TRASH, hidesName = hides, trashedAt = trashedAt, keepDays = keepDays,
        localPlacement = if (kind == TrashKind.RECORDING) LocalPlacement.MOVED else LocalPlacement.NONE,
        origLocalUri = null, localParentUri = null, trashLocalUri = null, localSize = null, localModified = null,
        driveUri = null, driveSize = null, driveModified = null, sidecarUris = "", catalogJson = null,
        label = null, appKey = null, durationMs = null, bytes = bytes, lastTryAt = 0,
    )
}
