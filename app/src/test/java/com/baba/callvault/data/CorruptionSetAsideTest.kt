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
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G17-C r2 M1: a damaged database is RENAMED aside (all of its files), never deleted. Two ways in, both through the real wiring:
 * - a file that is not an SQLite file at all is set aside by the guard's own read, before anything opens it (the framework's open
 *   path does not keep a -wal beside such a file);
 * - damage SQLite finds deeper (a valid header, a broken page) reaches the app's open-helper callback, which sets the set aside
 *   instead of androidx's delete.
 * The framework then starts a new library, and the user is told: the gate shows the card that offers the old one back. When the
 * rename cannot be done, nothing opens and the file stays exactly as it is.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CorruptionSetAsideTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir: File get() = context.getDatabasePath("recordings.db").parentFile!!

    private fun damaged(): Map<String, List<Byte>> {
        dir.mkdirs()
        File(dir, "recordings.db").writeBytes(ByteArray(8192) { 0x5A })
        File(dir, "recordings.db-wal").writeBytes(ByteArray(48) { 0x11 })
        return mapOf("" to File(dir, "recordings.db").readBytes().toList(), "-wal" to File(dir, "recordings.db-wal").readBytes().toList())
    }

    @Test
    fun `a damaged library is set aside byte for byte, a new one starts, and the gate offers the old one back`() = runBlocking {
        val before = damaged()

        val count = RecordingDatabase.get(context).recordingDao().count()

        assertEquals("a new, empty library", 0, count)
        val sets = AsideFiles.sets(dir.list()!!.toSet(), "recordings.db")
        assertEquals("exactly one set, tagged damaged: ${dir.list()!!.toList()}", 1, sets.size)
        val base = sets.single().base
        assertEquals(AsideFiles.Tag.CORRUPT, sets.single().tag)
        assertEquals("the damaged file is kept byte for byte", before.getValue(""), File(dir, base).readBytes().toList())
        assertEquals("its -wal moved with it", before.getValue("-wal"), File(dir, "$base-wal").readBytes().toList())
        assertTrue("the user is still to be told", base in DataRestore.untoldCorrupt(context))

        val state = NewerDataGate.read(context)
        assertTrue("never a silent new library: $state", state is NewerDataGate.State.Offer && state.corrupt)
        assertEquals(listOf(base), (state as NewerDataGate.State.Offer).offers.map { it.base })
    }

    @Test
    fun `when the damaged file cannot be set aside, the open fails and nothing is deleted`() = runBlocking {
        val before = damaged()
        AsideFiles.renameOverride = { _, _ -> false }

        try {
            RecordingDatabase.get(context).recordingDao().count()
            fail("a damaged file that could not be set aside must not open as a new library")
        } catch (e: Exception) {
            assertTrue("got $e", generateSequence<Throwable>(e) { it.cause }.any { it is DataHeldException })
        }

        assertEquals(before.getValue(""), File(dir, "recordings.db").readBytes().toList())
        assertEquals(before.getValue("-wal"), File(dir, "recordings.db-wal").readBytes().toList())
        assertTrue(SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS) is SchemaGuard.Verdict.Held)
        assertFalse(AsideFiles.sets(dir.list()!!.toSet(), "recordings.db").any())
        val state = NewerDataGate.read(context)
        assertTrue("the held card, not the app: $state", state is NewerDataGate.State.Held)
    }

    @Test
    fun `damage SQLite finds in a page reaches the callback, which sets the library aside instead of deleting it`() = runBlocking {
        val db = RecordingDatabase.build(context, "recordings.db")
        repeat(400) { db.recordingDao().upsert(RecordingEntry("call-$it-with-a-long-name.ogg", localUri = "content://dev/$it", lastModified = it.toLong(), origin = RecordingOrigin.RECORDED)) }
        db.close()
        val main = File(dir, "recordings.db")
        val pageSize = SQLiteDatabase.openDatabase(main.path, null, SQLiteDatabase.OPEN_READONLY).use { raw ->
            raw.rawQuery("PRAGMA page_size", null).use { c -> c.moveToFirst(); c.getInt(0) }
        }
        // Page 1 (the header and the schema) stays valid; every table and index page after it is broken.
        val bytes = main.readBytes()
        for (i in pageSize until bytes.size) bytes[i] = 0x5A
        main.writeBytes(bytes)
        assertEquals("the header is still valid: the guard lets Room open it", SchemaGuard.Verdict.Ok, SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS))

        runCatching { RecordingDatabase.get(context).recordingDao().count() }

        val sets = AsideFiles.sets(dir.list()!!.toSet(), "recordings.db")
        assertEquals("set aside, not deleted: ${dir.list()!!.toList()}", 1, sets.size)
        assertEquals(AsideFiles.Tag.CORRUPT, sets.single().tag)
        assertEquals("byte for byte", bytes.toList(), File(dir, sets.single().base).readBytes().toList())
        assertTrue(sets.single().base in DataRestore.untoldCorrupt(context))
    }
}
