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
}
