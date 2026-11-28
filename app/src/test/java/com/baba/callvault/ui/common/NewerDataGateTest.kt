/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.SchemaGuard
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G17-C (§14.1 "root screen gate", `NewerDataScreenTest`): the state both activities draw from. NEWER shows the card, never the app.
 * There is no Compose UI test library in the unit tests, so the card itself is checked on a device (U7); DatabaseWorkersGuardTest
 * pins that every activity reads this gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NewerDataGateTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `a newer database gives the card, with the version that saved it`() = runBlocking {
        TranscriptDatabase.build(context, "transcripts.db").apply { noteDao().note("x"); close() }
        SQLiteDatabase.openDatabase(context.getDatabasePath("transcripts.db").path, null, SQLiteDatabase.OPEN_READWRITE)
            .use { it.version = TranscriptDatabase.SCHEMA_VERSION + 2 }

        val state = NewerDataGate.read(context, savedBy = "2.6.0")

        assertTrue("got $state", state is NewerDataGate.State.Newer)
        state as NewerDataGate.State.Newer
        assertEquals("2.6.0", state.savedBy)
        assertEquals(setOf(SchemaGuard.Db.TRANSCRIPTS), state.dbs.keys)
    }

    @Test
    fun `readable data gives the app`() = runBlocking {
        assertEquals(NewerDataGate.State.Usable, NewerDataGate.read(context, savedBy = null))
    }

    // ---- r2 M3: a newer file the pre-read cannot judge goes to the card (refuse and keep), never to a crash, on every launch ----

    private fun newerRecordingsWithARow(): Int = runBlocking {
        val db = RecordingDatabase.build(context, "recordings.db")
        db.recordingDao().upsert(RecordingEntry("a.ogg", localUri = "content://dev/a", lastModified = 1L, origin = RecordingOrigin.RECORDED))
        db.close()
        val newer = RecordingDatabase.SCHEMA_VERSION + 1
        SQLiteDatabase.openDatabase(context.getDatabasePath("recordings.db").path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.version = newer
            // As on a phone, where Room keeps its files in WAL mode (Robolectric's Room uses a rollback journal). In rollback mode the
            // forced open's switch to WAL rewrites the journal-mode header bytes before SQLite reports the downgrade (no row changes).
            it.rawQuery("PRAGMA journal_mode=WAL", null).use { c -> c.moveToFirst() }
        }
        newer
    }

    private fun rows(): Int = SQLiteDatabase.openDatabase(context.getDatabasePath("recordings.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        db.rawQuery("SELECT COUNT(*) FROM recordings", null).use { c -> c.moveToFirst(); c.getInt(0) }
    }

    @Test
    fun `r2 M3 - a newer file the pre-read could not judge shows the card on every launch, and keeps every row`() = runBlocking {
        val newer = newerRecordingsWithARow()
        val mainBefore = context.getDatabasePath("recordings.db").readBytes().toList()
        repeat(3) { launch ->
            IsolatedDbRule.newProcess()
            SchemaGuard.readOverride = { _, _ -> SchemaGuard.Verdict.Unknown("forced by the test") }

            val state = NewerDataGate.read(context, savedBy = "2.6.0")

            assertTrue("launch $launch: the card, never the app or a crash: $state", state is NewerDataGate.State.Newer)
            assertEquals(newer, (state as NewerDataGate.State.Newer).dbs.getValue(SchemaGuard.Db.RECORDINGS).found)
        }
        IsolatedDbRule.newProcess()
        assertEquals("nothing was dropped", 1, rows())
        assertEquals("the main file is unchanged", mainBefore, context.getDatabasePath("recordings.db").readBytes().toList())
    }

    @Test
    fun `r2 M3 - a database that cannot be opened at all is HELD - the card, not the app`() = runBlocking {
        val path = context.getDatabasePath("recordings.db")
        File(path, "keep").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1)) } // a folder where the file should be

        val state = NewerDataGate.read(context)

        assertTrue("got $state", state is NewerDataGate.State.Held)
        assertEquals(setOf(SchemaGuard.Db.RECORDINGS), (state as NewerDataGate.State.Held).dbs)
        assertTrue("left exactly as it is", File(path, "keep").readBytes().contentEquals(byteArrayOf(1)))
        path.deleteRecursively()
        Unit
    }

    @Test
    fun `the set-aside confirm no longer says a restore does not exist`() {
        val body = context.getString(R.string.newer_data_set_aside_body)
        assertFalse(body, body.contains("not available yet"))
        assertTrue(body, body.contains("bring the data back"))
    }
}
