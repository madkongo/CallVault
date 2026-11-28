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
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G17-C (design review r2 M5-2, carry "no permanent lock-out"): the user's own way out when the newer build is gone. "Put this data
 * aside and start a new library" RENAMES the database and its -wal/-shm/-journal companions (never deletes, never overwrites), and
 * an interrupted set-aside is finished before anything opens the database again. Only a database the guard reads as NEWER can be
 * set aside.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DataSetAsideTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir: File get() = context.getDatabasePath("recordings.db").parentFile!!
    private val now = 1_764_300_000_000L

    private fun newerRecordings(): Int = runBlocking {
        val db = RecordingDatabase.build(context, "recordings.db")
        db.recordingDao().upsert(RecordingEntry("a.ogg", localUri = "content://dev/a", lastModified = 1L, origin = RecordingOrigin.RECORDED))
        db.close()
        val newer = RecordingDatabase.SCHEMA_VERSION + 1
        SQLiteDatabase.openDatabase(File(dir, "recordings.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = newer }
        // Companions with known bytes, as a WAL-mode database leaves them.
        File(dir, "recordings.db-wal").writeBytes(byteArrayOf(1, 2, 3))
        File(dir, "recordings.db-shm").writeBytes(byteArrayOf(4, 5))
        newer
    }

    private fun names(): Set<String> = dir.list().orEmpty().toSet()

    @Test
    fun `setting aside renames every file, deletes nothing, and the next open starts a new library`() = runBlocking {
        val newer = newerRecordings()
        val mainBytes = File(dir, "recordings.db").readBytes()
        assertTrue(SchemaGuard.isNewer(context, SchemaGuard.Db.RECORDINGS))
        val countBefore = names().size

        val outcome = DataSetAside.setAside(context, SchemaGuard.Db.RECORDINGS, now)

        assertTrue("got $outcome", outcome is DataSetAside.Outcome.Done)
        val base = (outcome as DataSetAside.Outcome.Done).asideBase
        assertTrue("the name says what it is: $base", base.startsWith("recordings.db.newer-v$newer-"))
        val after = names()
        assertFalse(after.contains("recordings.db"))
        assertFalse(after.contains("recordings.db-wal"))
        assertFalse(after.contains("recordings.db-shm"))
        assertArrayEquals("the main file is moved byte for byte", mainBytes, File(dir, base).readBytes())
        assertArrayEquals(byteArrayOf(1, 2, 3), File(dir, "$base-wal").readBytes())
        // The -shm is SQLite's rebuildable index, not data: the guard's read-only open re-initialises it. It must still move.
        assertTrue("the -shm moved with the rest", "$base-shm" in after)
        assertEquals("nothing deleted: the same number of files", countBefore, after.size)
        assertEquals(3, DataSetAside.asideFiles(context, SchemaGuard.Db.RECORDINGS).size)

        assertFalse("the guard forgets the refusal", SchemaGuard.isNewer(context, SchemaGuard.Db.RECORDINGS))
        assertEquals("a new, empty library", 0, RecordingDatabase.get(context).recordingDao().count())
        SQLiteDatabase.openDatabase(File(dir, base).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM recordings", null).use { c -> c.moveToFirst(); assertEquals("the old row is in the set-aside file", 1, c.getInt(0)) }
        }
    }

    @Test
    fun `a set-aside never overwrites a file already at the target name`() {
        val newer = newerRecordings()
        val taken = DataSetAside.asideBaseFor(SchemaGuard.Db.RECORDINGS, newer, now)
        File(dir, taken).writeBytes(byteArrayOf(9, 9, 9))

        val outcome = DataSetAside.setAside(context, SchemaGuard.Db.RECORDINGS, now)

        assertTrue("got $outcome", outcome is DataSetAside.Outcome.Done)
        assertTrue("another name was chosen", (outcome as DataSetAside.Outcome.Done).asideBase != taken)
        assertArrayEquals("the existing file is untouched", byteArrayOf(9, 9, 9), File(dir, taken).readBytes())
    }

    @Test
    fun `an interrupted set-aside is finished before the guard reads the database`() {
        val newer = newerRecordings()
        val base = DataSetAside.asideBaseFor(SchemaGuard.Db.RECORDINGS, newer, now)
        // What a process death right after the journal and the first rename leaves.
        DataSetAside.writeJournal(context, SchemaGuard.Db.RECORDINGS, base)
        assertTrue(File(dir, "recordings.db").renameTo(File(dir, base)))
        SchemaGuard.resetForTest() // a new process

        assertEquals(SchemaGuard.Verdict.Ok, SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS))

        val after = names()
        assertFalse("the companions followed the main file", after.contains("recordings.db-wal") || after.contains("recordings.db-shm"))
        assertArrayEquals(byteArrayOf(1, 2, 3), File(dir, "$base-wal").readBytes())
        assertFalse("the journal is gone once finished", after.any { it.endsWith(DataSetAside.JOURNAL_SUFFIX) })
    }

    @Test
    fun `a database that is not newer is never set aside`() = runBlocking {
        RecordingDatabase.build(context, "recordings.db").apply { recordingDao().count(); close() }
        val outcome = DataSetAside.setAside(context, SchemaGuard.Db.RECORDINGS, now)
        assertTrue("got $outcome", outcome is DataSetAside.Outcome.Failed)
        assertTrue(names().contains("recordings.db"))
    }

    // ---- r2 M2: an interrupted step with an unreadable journal fails CLOSED; r2 Kotlin M1: a retry never splits the files ----

    /** Every file of the folder, with its bytes. */
    private fun snapshot(): Map<String, List<Byte>> = dir.listFiles().orEmpty().filter { it.isFile }.associate { it.name to it.readBytes().toList() }

    private fun assertRefusedByGet() {
        try {
            RecordingDatabase.get(context)
            fail("get() must refuse a held database")
        } catch (e: DataHeldException) {
            assertEquals(SchemaGuard.Db.RECORDINGS, e.db)
        }
    }

    @Test
    fun `r2 M2 - a torn journal with the main file moved finishes from the files present, and keeps every byte`() {
        val newer = newerRecordings()
        val base = DataSetAside.asideBaseFor(SchemaGuard.Db.RECORDINGS, newer, now)
        val main = File(dir, "recordings.db").readBytes()
        assertTrue(File(dir, "recordings.db").renameTo(File(dir, base)))
        File(dir, "recordings.db" + DataSetAside.JOURNAL_SUFFIX).writeText("") // the power cut came before the journal reached the disk
        SchemaGuard.resetForTest()

        assertEquals(SchemaGuard.Verdict.Ok, SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS))

        val after = names()
        assertFalse("no live companion is left for a new database to meet", after.any { it == "recordings.db-wal" || it == "recordings.db-shm" })
        assertArrayEquals(main, File(dir, base).readBytes())
        assertArrayEquals("the -wal joined its own main file", byteArrayOf(1, 2, 3), File(dir, "$base-wal").readBytes())
        assertArrayEquals(byteArrayOf(4, 5), File(dir, "$base-shm").readBytes())
        assertFalse("the torn journal is never read again", after.contains("recordings.db" + DataSetAside.JOURNAL_SUFFIX))
    }

    @Test
    fun `r2 M2 - a torn journal that two sets could own HOLDS the database and moves nothing`() {
        val newer = newerRecordings()
        val base = DataSetAside.asideBaseFor(SchemaGuard.Db.RECORDINGS, newer, now)
        assertTrue(File(dir, "recordings.db").renameTo(File(dir, base)))
        File(dir, DataSetAside.asideBaseFor(SchemaGuard.Db.RECORDINGS, newer, now - 86_400_000L)).writeBytes(byteArrayOf(7, 7))
        File(dir, "recordings.db" + DataSetAside.JOURNAL_SUFFIX).writeText("recordings.db.newer-v")
        SchemaGuard.resetForTest()
        val before = snapshot()

        val verdict = SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS)

        assertTrue("got $verdict", verdict is SchemaGuard.Verdict.Held)
        assertRefusedByGet()
        assertEquals("nothing moved, nothing deleted, no byte changed", before, snapshot())
        assertFalse("Room never created a database beside the live -wal", names().contains("recordings.db"))
    }

    @Test
    fun `r2 M2 - a live -wal with no main file and no journal HOLDS the database`() {
        newerRecordings()
        assertTrue(File(dir, "recordings.db").renameTo(File(dir, "recordings.db.moved-away")))
        SchemaGuard.resetForTest()
        val before = snapshot()

        assertTrue(SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS) is SchemaGuard.Verdict.Held)
        assertRefusedByGet()
        assertTrue("the worker skip covers a held database too", SchemaGuard.refusedAny(context))
        assertEquals(before, snapshot())
        assertFalse(names().contains("recordings.db"))
    }

    @Test
    fun `r2 M2 - a journal whose step cannot finish HOLDS the database, and keeps every byte`() {
        val newer = newerRecordings()
        val base = DataSetAside.asideBaseFor(SchemaGuard.Db.RECORDINGS, newer, now)
        DataSetAside.writeJournal(context, SchemaGuard.Db.RECORDINGS, base)
        assertTrue(File(dir, "recordings.db").renameTo(File(dir, base)))
        File(dir, "$base-wal").writeBytes(byteArrayOf(8)) // the target name is taken: the move must stop, never rename over it
        SchemaGuard.resetForTest()
        val before = snapshot()

        assertTrue(SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS) is SchemaGuard.Verdict.Held)
        assertRefusedByGet()
        assertEquals(before, snapshot())
    }

    @Test
    fun `r2 Kotlin M1 - a retry after a half-failed rename finishes under the FIRST name, so the files never split`() {
        newerRecordings()
        val walBytes = File(dir, "recordings.db-wal").readBytes()
        var refuse = 2 // the first try and the re-read right after it
        AsideFiles.renameOverride = { from, to ->
            if (from.name == "recordings.db-wal" && refuse > 0) { refuse--; false } else from.renameTo(to)
        }

        val first = DataSetAside.setAside(context, SchemaGuard.Db.RECORDINGS, now)
        assertTrue("got $first", first is DataSetAside.Outcome.Failed)
        assertTrue("a half-moved database is held, never read as new", SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS) is SchemaGuard.Verdict.Held)

        val retry = DataSetAside.setAside(context, SchemaGuard.Db.RECORDINGS, now + 60_000L)

        assertTrue("got $retry", retry is DataSetAside.Outcome.Done)
        val sets = AsideFiles.sets(names(), "recordings.db")
        assertEquals("ONE set, not two: ${names()}", 1, sets.size)
        val base = sets.single().base
        assertEquals("the retry reused the journal's base", DataSetAside.asideBaseFor(SchemaGuard.Db.RECORDINGS, RecordingDatabase.SCHEMA_VERSION + 1, now), base)
        assertArrayEquals(walBytes, File(dir, "$base-wal").readBytes())
        assertTrue("$base-shm" in names())
        assertFalse(names().any { it == "recordings.db-wal" || it == "recordings.db-shm" })
        assertEquals(SchemaGuard.Verdict.Ok, SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS))
    }

    @Test
    fun `r2 - the rename itself changes no byte of the main file, the -wal or the -shm`() {
        newerRecordings()
        assertTrue(SchemaGuard.isNewer(context, SchemaGuard.Db.RECORDINGS)) // the guard's read happens first
        val before = listOf("", "-wal", "-shm").associateWith { File(dir, "recordings.db$it").readBytes().toList() }

        val base = (DataSetAside.setAside(context, SchemaGuard.Db.RECORDINGS, now) as DataSetAside.Outcome.Done).asideBase

        listOf("", "-wal", "-shm").forEach { assertEquals("recordings.db$it moved byte for byte", before.getValue(it), File(dir, "$base$it").readBytes().toList()) }
    }
}
