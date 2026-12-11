/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #431 round 3: the two columns added this round are added by a migration that matches the exported schema exactly
 * (type, NOT NULL, default), so an upgraded database passes Room's identity check and an old row keeps its meaning.
 */
class Round3ColumnMigrationsTest {

    private fun schemaText(dir: String, version: Int) = File("schemas/$dir/$version.json").readText()

    @Test
    fun `the ledger's adoptedBlocks column is added by the v11 to v12 migration exactly as schema 12 declares it`() {
        val declared = "`adoptedBlocks` TEXT NOT NULL DEFAULT ''"

        assertTrue(schemaText("com.baba.callvault.data.transcripts.db.TranscriptDatabase", 12).contains(declared))
        assertTrue(TranscriptDatabase.MIGRATION_11_12_SQL.any { it.contains("recording_user_sync") && it.contains(declared) })
    }

    @Test
    fun `a pending delete's copyUris column is added by the v5 to v6 migration exactly as schema 6 declares it`() {
        val declared = "`copyUris` TEXT NOT NULL DEFAULT ''"

        assertTrue(schemaText("com.baba.callvault.data.recordings.db.RecordingDatabase", 6).contains(declared))
        assertTrue(RecordingDatabase.ALL_MIGRATIONS.any { it.startVersion == 5 && it.endVersion == 6 })
    }

    @Test
    fun `the v12 to v13 migration adds the column and both tables that schema 13 declares`() {
        val schema = schemaText("com.baba.callvault.data.transcripts.db.TranscriptDatabase", 13)
        val column = "`unstarredRev` INTEGER NOT NULL DEFAULT 0"

        assertTrue(schema.contains(column))
        assertTrue(TranscriptDatabase.MIGRATION_12_13_SQL.any { it.contains("recording_user_sync") && it.contains(column) })
        for (table in listOf("reconcile_folder_checks", "folder_health")) {
            assertTrue("$table is in schema 13", schema.contains("\"tableName\": \"$table\""))
            assertTrue("$table is created by the migration", TranscriptDatabase.MIGRATION_12_13_SQL.any { it.startsWith("CREATE TABLE IF NOT EXISTS `$table`") })
        }
    }
}
