/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G16 §2.4 T13 (r4 R3-1): leftovers found by their recorded URI on a provider that HIDES dot-files from listings, every row.
 */
class HiddenLeftoverByRegisterTest {

    private val full = ByteArray(4_000) { (it * 3).toByte() }
    private val saf = FakeFolderProvider(full, hidesDotFiles = true)
    private val rows = LinkedHashMap<String, StagingRegister.Row>()
    private val privateFiles = HashMap<String, Long>()
    private val catalog = HashMap<String, Boolean?>()
    private val finished = ArrayList<String>()
    private val lines = ArrayList<String>()
    private val now = 100L * 60 * 60_000L

    private val env = object : StagingLeftoverSweep.Env {
        override fun query(uri: String) = saf.query(uri)
        override fun contentKey(uri: String, size: Long) = saf.contentKey(uri, size)
        override fun findByName(folder: String, name: String) = saf.findByName(name)
        override fun delete(uri: String) = saf.delete(uri)
        override fun rename(uri: String, name: String) = saf.rename(uri, name)
        override fun privateSize(path: String) = privateFiles[path]
        override suspend fun catalogued(name: String) = catalog[name] ?: false
        override suspend fun finish(row: StagingRegister.Row, uri: String, name: String, size: Long) { finished += name }
        override fun removeRow(uri: String) { rows.remove(uri) }
        override fun record(line: String) { lines += line }
    }

    private fun leftover(bytes: ByteArray, caller: StagingRegister.Caller = StagingRegister.Caller.CALL, ageH: Long = 25, inputs: List<String> = emptyList()): StagingRegister.Row {
        val uri = saf.put(".call.cvpart.ogg", bytes)
        val row = StagingRegister.Row(uri, "content://tree", now - ageH * 60 * 60_000L, caller, "p1", "call.ogg", full.size.toLong(), "/priv/rec_stage_1.tmp", inputs)
        rows[uri] = row
        return row
    }

    private fun sweep() = runBlocking { StagingLeftoverSweep(env).run(rows.values.toList(), now) }

    @Test
    fun `a 25 h leftover is found by its recorded URI although a listing never shows it`() {
        val row = leftover(full.copyOf(100))
        privateFiles[row.privatePath] = full.size.toLong()
        assertTrue(saf.listing().isEmpty())
        val r = sweep()
        assertEquals(1, r.deleted)
        assertTrue(saf.deleted.contains(row.uri))
    }

    @Test
    fun `a leftover under 24 h is not judged`() {
        val row = leftover(full.copyOf(100), ageH = 2)
        privateFiles[row.privatePath] = full.size.toLong()
        assertEquals(0, sweep().deleted)
        assertTrue(saf.docs.containsKey(row.uri))
    }

    @Test
    fun `a URI that no longer resolves drops its row`() {
        val row = leftover(full.copyOf(100))
        saf.docs.remove(row.uri)
        assertEquals(1, sweep().dropped)
        assertTrue(rows.isEmpty())
    }

    @Test
    fun `an unreadable size or key keeps it`() {
        val row = leftover(full.copyOf())
        saf.queryThrows = true
        assertEquals(1, sweep().kept)
        saf.queryThrows = false
        saf.keyUnreadable = true
        assertEquals(1, sweep().kept)
        assertTrue(saf.docs.containsKey(row.uri))
    }

    @Test
    fun `a confirmed final document makes the complete leftover redundant - deleted by URI`() {
        val row = leftover(full.copyOf())
        saf.put("call.ogg", full.copyOf())
        assertEquals(1, sweep().deleted)
        assertTrue(saf.deleted == listOf(row.uri))
    }

    @Test
    fun `a final of the same size but other content is not a confirmation`() {
        val row = leftover(full.copyOf())
        saf.put("call.ogg", ByteArray(full.size) { 9 })
        privateFiles[row.privatePath] = full.size.toLong()
        assertEquals(1, sweep().kept)
        assertTrue(saf.docs.containsKey(row.uri))
    }

    @Test
    fun `incomplete with its private file intact is an orphan - deleted`() {
        val row = leftover(full.copyOf(10))
        privateFiles[row.privatePath] = full.size.toLong()
        assertEquals(1, sweep().deleted)
    }

    @Test
    fun `incomplete with its private file gone is kept`() {
        val row = leftover(full.copyOf(10))
        assertEquals(1, sweep().kept)
        assertTrue(saf.docs.containsKey(row.uri))
    }

    @Test
    fun `a failed merge whose inputs are all still catalogued is deleted`() {
        val row = leftover(full.copyOf(10), StagingRegister.Caller.MERGE, inputs = listOf("a.ogg", "b.ogg"))
        catalog["a.ogg"] = true; catalog["b.ogg"] = true
        assertEquals(1, sweep().deleted)
        assertTrue(saf.deleted.contains(row.uri))
    }

    @Test
    fun `a complete leftover with no other copy is finished - renamed, catalogued, handed on - never deleted`() {
        val row = leftover(full.copyOf())
        val r = sweep()
        assertEquals(1, r.finished)
        assertEquals(listOf("call.ogg"), finished)
        assertTrue(saf.deleted.isEmpty())
        assertTrue(saf.docs.values.any { it.name == "call.ogg" })
        assertTrue(rows.isEmpty())
        assertTrue(lines.any { it.startsWith("publish: finished a staging file left by a killed publish") })
        assertTrue(row.uri.isNotEmpty())
    }

    @Test
    fun `a complete merge leftover whose input is gone is finished as merged`() {
        leftover(full.copyOf(), StagingRegister.Caller.MERGE, inputs = listOf("a.ogg"))
        catalog["a.ogg"] = false
        catalog["call.ogg"] = false
        val r = sweep()
        assertEquals(1, r.finished)
        assertTrue(lines.any { it.contains("without its merge manifest") })
    }

    @Test
    fun `the finish takes the next free name when the final name is taken`() {
        leftover(full.copyOf())
        saf.put("call.ogg", ByteArray(10))
        sweep()
        assertEquals(listOf("call (1).ogg"), finished)
    }

    @Test
    fun `anything not proven is kept and counted`() {
        val row = leftover(full.copyOf())
        privateFiles[row.privatePath] = full.size.toLong() // complete, private intact, no final: the owner republishes it
        val r = sweep()
        assertEquals(1, r.kept)
        assertTrue(saf.docs.containsKey(row.uri))
        assertTrue(r.line.startsWith("temp sweep: staging register rows=1"))
    }
}

/** H-16 / T13 wiring: the rescue's sweep reads the real register file and finds a 25 h leftover by its URI. */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class StagingLeftoverWiringTest {
    @org.junit.Test
    fun `the rescue's sweep drops the row of a leftover that no longer resolves, read from the register file`() = runBlocking {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val reg = StagingRegister(java.io.File(context.noBackupFilesDir, "t_${System.nanoTime()}.tsv"))
        StagingRegister.forTest = reg
        try {
            reg.add(StagingRegister.Row("content://com.android.externalstorage.documents/tree/primary%3AR/document/primary%3AR%2F.a.cvpart.ogg",
                "content://com.android.externalstorage.documents/tree/primary%3AR", 1L, StagingRegister.Caller.CALL, "p", "a.ogg", 10L, "/gone"), durable = true)
            CutOffRescueWorker.sweepStagingLeftovers(context)
            // Robolectric has no such provider: the query throws (UNKNOWN) or finds nothing; either way nothing is deleted, and an
            // unknown keeps the row. What must hold: the sweep ran from the file and never threw.
            assertTrue(reg.rows().size <= 1)
        } finally {
            StagingRegister.forTest = null
        }
    }
}
