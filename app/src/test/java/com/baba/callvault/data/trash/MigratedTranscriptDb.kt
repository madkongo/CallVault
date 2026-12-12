/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals

/**
 * #539 part D: the app's own transcripts.db, written as schema 15 (from the exported JSON) and opened through the production
 * [TranscriptDatabase.get], so every text-trash test runs on the REAL migrated v16 schema (MIGRATION_15_16), not on a fresh create.
 */
internal object MigratedTranscriptDb {

    private const val DIR = "schemas/com.baba.callvault.data.transcripts.db.TranscriptDatabase"
    private const val FILE = "transcripts.db"

    /** Closes and deletes any open instance, writes a v15 file, and opens it through the app's builder (which migrates it). */
    fun open(context: Context): TranscriptDatabase {
        IsolatedDbRule.reset()
        val file = context.getDatabasePath(FILE).apply { parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val v15 = JSONObject(File("$DIR/15.json").readText()).getJSONObject("database")
            val entities = v15.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                val table = e.getString("tableName")
                db.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
                e.optJSONArray("contentSyncTriggers")?.let { t -> for (j in 0 until t.length()) db.execSQL(t.getString(j)) }
                e.optJSONArray("indices")?.let { idx ->
                    for (j in 0 until idx.length()) db.execSQL(idx.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val setup = v15.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.version = 15
        }
        val room = TranscriptDatabase.get(context)
        assertEquals("opened through MIGRATION_15_16", 16, room.openHelper.writableDatabase.version)
        return room
    }
}
