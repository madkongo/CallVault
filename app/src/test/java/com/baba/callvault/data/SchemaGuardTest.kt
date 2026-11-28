/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G17-C (N2-047, design W3-G17 §14.1 N1 + design review r2 M5-1), `SchemaGuardTest`: every row of the guard's table, for both
 * databases. A file written by a newer build is refused BEFORE Room is built (no instance exists afterwards), the file's tables and
 * rows are unchanged, and a newer file that the read-only pre-read could not judge (UNKNOWN) is still refused, exactly, by the
 * open-time backstop (SQLite's own old > new), never wiped and never a crash of another kind.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SchemaGuardTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun file(name: String): File = context.getDatabasePath(name)

    private fun writeRecordingsAt(version: Int) = runBlocking {
        val db = RecordingDatabase.build(context, "recordings.db")
        db.recordingDao().upsert(RecordingEntry("a.ogg", localUri = "content://dev/a", lastModified = 1L, origin = RecordingOrigin.RECORDED))
        db.close()
        SQLiteDatabase.openDatabase(file("recordings.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = version }
    }

    private fun writeTranscriptsAt(version: Int) = runBlocking {
        val db = TranscriptDatabase.build(context, "transcripts.db")
        db.noteDao().upsertNote(RecordingNoteEntry("a.ogg", "my note", 1L))
        db.close()
        SQLiteDatabase.openDatabase(file("transcripts.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = version }
    }

    private fun rawCount(name: String, table: String): Int =
        SQLiteDatabase.openDatabase(file(name).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM $table", null).use { c -> c.moveToFirst(); c.getInt(0) }
        }

    private fun rawVersion(name: String): Int =
        SQLiteDatabase.openDatabase(file(name).path, null, SQLiteDatabase.OPEN_READONLY).use { it.version }

    @Test
    fun `each guarded version is the database's newest exported schema`() {
        mapOf(
            SchemaGuard.Db.RECORDINGS to RecordingDatabase::class.java.name,
            SchemaGuard.Db.TRANSCRIPTS to TranscriptDatabase::class.java.name,
        ).forEach { (db, fqcn) ->
            val newest = File("schemas/$fqcn").listFiles().orEmpty().mapNotNull { it.name.removeSuffix(".json").toIntOrNull() }.maxOrNull()
            assertEquals("${db.fileName}: the guard must read the same version Room builds", newest, db.expected)
        }
    }

    @Test
    fun `no file reads OK, and nothing is created by looking`() {
        assertEquals(SchemaGuard.Verdict.Ok, SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS))
        assertEquals(SchemaGuard.Verdict.Ok, SchemaGuard.verdict(context, SchemaGuard.Db.TRANSCRIPTS))
        assertTrue("the guard must never create a database", context.databaseList().none { it == "recordings.db" || it == "transcripts.db" })
    }

    @Test
    fun `a file at this build's version or older reads OK`() {
        writeRecordingsAt(RecordingDatabase.SCHEMA_VERSION)
        assertEquals(SchemaGuard.Verdict.Ok, SchemaGuard.readFile(file("recordings.db"), RecordingDatabase.SCHEMA_VERSION))
        assertEquals(SchemaGuard.Verdict.Ok, SchemaGuard.readFile(file("recordings.db"), RecordingDatabase.SCHEMA_VERSION + 3))
    }

    @Test
    fun `an unreadable file is UNKNOWN, never NEWER`() {
        val f = file("recordings.db")
        f.parentFile?.mkdirs()
        f.writeBytes(ByteArray(4096) { 0x5A })
        val verdict = SchemaGuard.readFile(f, RecordingDatabase.SCHEMA_VERSION)
        assertTrue("got $verdict", verdict is SchemaGuard.Verdict.Unknown)
    }

    /** Every file of [name]'s set, by suffix, with its bytes ("" = the main file). */
    private fun bytesOf(name: String): Map<String, List<Byte>> =
        listOf("", "-wal", "-shm", "-journal").mapNotNull { suffix -> file("$name$suffix").takeIf { it.parentFile!!.list()!!.contains(it.name) }?.let { suffix to it.readBytes().toList() } }.toMap()

    @Test
    fun `r2 H1 - a corrupt file keeps every byte, companions included, and reads unreadable`() {
        val f = file("recordings.db")
        f.parentFile?.mkdirs()
        f.writeBytes(ByteArray(4096) { 0x5A })
        file("recordings.db-wal").writeBytes(ByteArray(64) { 0x11 })
        file("recordings.db-shm").writeBytes(ByteArray(32) { 0x22 })
        file("recordings.db-journal").writeBytes(ByteArray(16) { 0x33 })
        val before = bytesOf("recordings.db")

        val verdict = SchemaGuard.readFile(f, RecordingDatabase.SCHEMA_VERSION)

        assertTrue("got $verdict", verdict is SchemaGuard.Verdict.Unknown)
        assertEquals("the read-only pre-read must never delete or change a database file (Q39)", before, bytesOf("recordings.db"))
    }

    @Test
    fun `r2 H1 - a file cut to half a page keeps its bytes`() {
        val full = runBlocking {
            RecordingDatabase.build(context, "recordings.db").apply { recordingDao().count(); close() }
            file("recordings.db").readBytes()
        }
        file("recordings.db").writeBytes(full.copyOf(2048))
        val before = bytesOf("recordings.db")

        val verdict = SchemaGuard.readFile(file("recordings.db"), RecordingDatabase.SCHEMA_VERSION)

        assertTrue("a cut file is never NEWER: $verdict", verdict !is SchemaGuard.Verdict.Newer)
        assertEquals(before, bytesOf("recordings.db"))
    }

    @Test
    fun `r2 H1 + M1 - the guard's own verdict on a file that is not a database deletes nothing - it is set aside whole`() {
        val f = file("transcripts.db")
        f.parentFile?.mkdirs()
        f.writeBytes(ByteArray(8192) { 0x5A })
        file("transcripts.db-wal").writeBytes(ByteArray(64) { 0x44 })
        val before = bytesOf("transcripts.db")

        val verdict = SchemaGuard.verdict(context, SchemaGuard.Db.TRANSCRIPTS)

        assertEquals("set aside before anything opened it, so a new library may start", SchemaGuard.Verdict.Ok, verdict)
        val set = AsideFiles.sets(f.parentFile!!.list()!!.toSet(), "transcripts.db").single()
        assertEquals(AsideFiles.Tag.CORRUPT, set.tag)
        assertEquals("every byte of every file is kept, under the set-aside name", before, bytesOf(set.base))
        assertTrue("the user is to be told", set.base in DataRestore.untoldCorrupt(context))
    }

    @Test
    fun `a newer recordings file is refused before Room is built, and every row is kept`() {
        val newer = RecordingDatabase.SCHEMA_VERSION + 1
        writeRecordingsAt(newer)
        val before = bytesOf("recordings.db")

        assertEquals(SchemaGuard.Verdict.Newer(newer, RecordingDatabase.SCHEMA_VERSION), SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS))
        assertEquals("the pre-read changes no byte of the newer file", before, bytesOf("recordings.db"))
        try {
            RecordingDatabase.get(context)
            fail("get() must refuse a newer file")
        } catch (e: DataFromNewerAppException) {
            assertEquals(SchemaGuard.Db.RECORDINGS, e.db)
            assertEquals(newer, e.found)
        }
        assertNull("Room must never be built for a newer file", IsolatedDbRule.current(RecordingDatabase::class.java))
        assertNull("getOrNull answers null on a newer file", RecordingDatabase.getOrNull(context))
        assertTrue(SchemaGuard.newerAny(context))
        assertEquals("the row is still there", 1, rawCount("recordings.db", "recordings"))
        assertEquals("the version is untouched", newer, rawVersion("recordings.db"))
    }

    @Test
    fun `a newer transcripts file is refused before Room is built, and the note is kept`() {
        val newer = TranscriptDatabase.SCHEMA_VERSION + 1
        writeTranscriptsAt(newer)

        try {
            TranscriptDatabase.get(context)
            fail("get() must refuse a newer file")
        } catch (e: DataFromNewerAppException) {
            assertEquals(SchemaGuard.Db.TRANSCRIPTS, e.db)
        }
        assertNull(IsolatedDbRule.current(TranscriptDatabase::class.java))
        assertNull(TranscriptDatabase.getOrNull(context))
        assertEquals(1, rawCount("transcripts.db", "recording_notes"))
        assertEquals(newer, rawVersion("transcripts.db"))
    }

    @Test
    fun `a newer file the pre-read could not judge is refused at open by the exact backstop, and kept`() = runBlocking {
        val newer = RecordingDatabase.SCHEMA_VERSION + 1
        writeRecordingsAt(newer)
        // The narrow case M5-1 closes: the read-only pre-read failed (for example an unreadable -shm), so the verdict is UNKNOWN
        // and Room opens as today. SQLite itself then reports old > new.
        SchemaGuard.readOverride = { _, _ -> SchemaGuard.Verdict.Unknown("forced by the test") }

        val db = RecordingDatabase.get(context)
        try {
            db.recordingDao().count()
            fail("the open must refuse a downgrade")
        } catch (e: DataFromNewerAppException) {
            assertEquals(newer, e.found)
            assertEquals(RecordingDatabase.SCHEMA_VERSION, e.expected)
        }
        assertEquals("the backstop's verdict is sticky", SchemaGuard.Verdict.Newer(newer, RecordingDatabase.SCHEMA_VERSION), SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS))
        assertTrue(SchemaGuard.newerAny(context))
        db.close()
        assertEquals("nothing was dropped", 1, rawCount("recordings.db", "recordings"))
        assertEquals(newer, rawVersion("recordings.db"))
    }
}
