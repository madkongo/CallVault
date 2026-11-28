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
import com.baba.callvault.ui.common.NewerDataGate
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
 * G17-C r2, the restore path: a build that can read a set-aside database offers "Bring back the data put aside on <date>" and brings
 * it back by RENAMING (all of its files), never over a library in use: that one is set aside first, and only when the caller allows
 * it. While Room has the database open the restore waits for the next process, which carries it out before anything opens it.
 * Every case checks the bytes of every file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DataRestoreTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir: File get() = context.getDatabasePath("recordings.db").parentFile!!
    private val now = 1_764_300_000_000L
    private val base = "recordings.db.newer-v${RecordingDatabase.SCHEMA_VERSION}-20261101-101010"

    /** A set written by a build at THIS version (a newer build, set aside by an older one): main file with one row, and a -wal. */
    private fun asideSetAtThisVersion(rows: Int = 1): Map<String, List<Byte>> = runBlocking {
        val db = RecordingDatabase.build(context, "staging.db")
        repeat(rows) { db.recordingDao().upsert(RecordingEntry("a$it.ogg", localUri = "content://dev/a$it", lastModified = 1L, origin = RecordingOrigin.RECORDED)) }
        db.close()
        assertTrue(File(dir, "staging.db").renameTo(File(dir, base)))
        File(dir, "$base-wal").writeBytes(ByteArray(0))
        mapOf("" to File(dir, base).readBytes().toList(), "-wal" to File(dir, "$base-wal").readBytes().toList())
    }

    private fun liveLibrary(): Map<String, List<Byte>> = runBlocking {
        RecordingDatabase.build(context, "recordings.db").apply { recordingDao().count(); close() }
        mapOf("" to File(dir, "recordings.db").readBytes().toList())
    }

    private fun names(): Set<String> = dir.list().orEmpty().toSet()

    private fun rows(path: File): Int = SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        db.rawQuery("SELECT COUNT(*) FROM recordings", null).use { c -> c.moveToFirst(); c.getInt(0) }
    }

    private fun offer(): DataRestore.Offer = DataRestore.offers(context).single { it.base == base }

    @Test
    fun `a set this build can read is offered, with its date`() {
        asideSetAtThisVersion()
        val offer = offer()
        assertEquals(SchemaGuard.Db.RECORDINGS, offer.db)
        assertTrue("the date comes from the name: ${offer.stampMs}", offer.stampMs != null && offer.stampMs!! > 0L)
        val state = runBlocking { NewerDataGate.read(context) }
        assertTrue("the card offers it before the app opens: $state", state is NewerDataGate.State.Offer)
    }

    @Test
    fun `a set newer than this build is never offered`() {
        asideSetAtThisVersion()
        SQLiteDatabase.openDatabase(File(dir, base).path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = RecordingDatabase.SCHEMA_VERSION + 1 }
        assertTrue(DataRestore.offers(context).none { it.base == base })
    }

    @Test
    fun `with no library in use it comes back at once, byte for byte`() = runBlocking {
        val set = asideSetAtThisVersion()

        val outcome = DataRestore.restore(context, offer(), setCurrentAsideFirst = false, nowMs = now)

        assertEquals(DataRestore.Outcome.Done, outcome)
        assertEquals(set.getValue(""), File(dir, "recordings.db").readBytes().toList())
        assertEquals(set.getValue("-wal"), File(dir, "recordings.db-wal").readBytes().toList())
        assertFalse("the set is now the library", names().any { it.startsWith(base) })
        assertEquals(1, RecordingDatabase.get(context).recordingDao().count())
    }

    @Test
    fun `a library in use is never overwritten - without leave nothing moves`() {
        val set = asideSetAtThisVersion()
        val live = liveLibrary()

        val outcome = DataRestore.restore(context, offer(), setCurrentAsideFirst = false, nowMs = now)

        assertEquals(DataRestore.Outcome.CurrentInTheWay, outcome)
        assertEquals(live.getValue(""), File(dir, "recordings.db").readBytes().toList())
        assertEquals(set.getValue(""), File(dir, base).readBytes().toList())
        assertEquals(set.getValue("-wal"), File(dir, "$base-wal").readBytes().toList())
    }

    @Test
    fun `with leave the library in use is set aside first, then the set comes back`() {
        val set = asideSetAtThisVersion(rows = 2)
        val live = liveLibrary()

        val outcome = DataRestore.restore(context, offer(), setCurrentAsideFirst = true, nowMs = now)

        assertEquals(DataRestore.Outcome.Done, outcome)
        assertEquals(set.getValue(""), File(dir, "recordings.db").readBytes().toList())
        val replaced = AsideFiles.sets(names(), "recordings.db").single { it.tag == AsideFiles.Tag.REPLACED }
        assertEquals("the library that was in use is kept byte for byte", live.getValue(""), File(dir, replaced.base).readBytes().toList())
        assertEquals(2, rows(File(dir, "recordings.db")))
        assertTrue("and it can be brought back the same way", DataRestore.offers(context).any { it.base == replaced.base })
    }

    @Test
    fun `while Room has the database open the restore waits, then the next process carries it out first`() = runBlocking {
        val set = asideSetAtThisVersion()
        val live = liveLibrary()
        RecordingDatabase.get(context).recordingDao().count() // Room is open in this process

        val outcome = DataRestore.restore(context, offer(), setCurrentAsideFirst = true, nowMs = now)

        assertEquals(DataRestore.Outcome.Staged, outcome)
        assertEquals("nothing moved while Room was open", live.getValue(""), File(dir, "recordings.db").readBytes().toList())
        assertEquals(set.getValue(""), File(dir, base).readBytes().toList())

        IsolatedDbRule.newProcess()
        assertEquals(SchemaGuard.Verdict.Ok, SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS))

        assertEquals("brought back before anything opened it", set.getValue(""), File(dir, "recordings.db").readBytes().toList())
        assertTrue(AsideFiles.sets(names(), "recordings.db").any { it.tag == AsideFiles.Tag.REPLACED })
        assertFalse("the request is done", names().any { it.endsWith(AsideFiles.REQUEST_SUFFIX) })
        assertEquals(1, RecordingDatabase.get(context).recordingDao().count())
    }

    @Test
    fun `r3 - the re-read after a staged restore leaves the open library's files alone`() = runBlocking {
        asideSetAtThisVersion()
        liveLibrary()
        RecordingDatabase.get(context).recordingDao().count() // Room is open
        val main = File(dir, "recordings.db").readBytes().toList()

        assertEquals(DataRestore.Outcome.Staged, DataRestore.restore(context, offer(), setCurrentAsideFirst = true, nowMs = now))

        assertEquals("the guard's re-read changed nothing under the live connection", main, File(dir, "recordings.db").readBytes().toList())
        assertTrue(names().contains(base))
        assertEquals(SchemaGuard.Verdict.Ok, SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS))
    }

    @Test
    fun `an interrupted restore is finished by the next read, main file last`() {
        val set = asideSetAtThisVersion()
        AsideFiles.writeJournal(dir, "recordings.db", AsideFiles.Op.RESTORE, base)
        assertTrue(File(dir, "$base-wal").renameTo(File(dir, "recordings.db-wal"))) // the companion moved, then the process died
        IsolatedDbRule.newProcess()

        assertEquals(SchemaGuard.Verdict.Ok, SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS))

        assertEquals(set.getValue(""), File(dir, "recordings.db").readBytes().toList())
        assertFalse(names().any { it.endsWith(AsideFiles.JOURNAL_SUFFIX) })
    }

    @Test
    fun `not now hides the offer and the app opens`() = runBlocking {
        asideSetAtThisVersion()
        DataRestore.dismiss(context, listOf(offer()))
        assertEquals(NewerDataGate.State.Usable, NewerDataGate.read(context))
        assertTrue("the set itself is kept", names().contains(base))
    }
}
