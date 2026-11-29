/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** G16 §2.4 (r4 R3-1, H-14; round 2 M2/M3): keyed by publish id, fails closed on a read error, keeps lines it cannot decode. */
class StagingRegisterTest {
    @get:Rule val tmp = TemporaryFolder()
    private var inline = 0
    private val later = ArrayList<java.io.File>()

    @After fun reset() {
        StagingNote.onSyncForTest = null; NoteSync.runForTest = null; NoteSync.onSyncForTest = null; StagingRegister.readForTest = null
    }

    private fun row(id: String, c: StagingRegister.Caller = StagingRegister.Caller.CALL, state: StagingRegister.State = StagingRegister.State.STAGED) =
        StagingRegister.Row(id, state, if (state == StagingRegister.State.STAGED) "content://u/$id" else null, ".a,b\t%c.cvpart.ogg",
            "content://tree", 5L, c, "a,b\t%c.ogg", 9L, "/x/$id", listOf("in,1.ogg", "in 2.ogg"))

    @Test
    fun `rows round-trip for all six callers, CREATING without a URI, STAGED with one`() {
        val reg = StagingRegister(java.io.File(tmp.root, "staging_docs.tsv"))
        StagingRegister.Caller.entries.forEachIndexed { i, c -> assertTrue(reg.put(row("p$i", c, if (i % 2 == 0) StagingRegister.State.CREATING else StagingRegister.State.STAGED), durable = true)) }
        val again = StagingRegister(java.io.File(tmp.root, "staging_docs.tsv")).rows()
        assertEquals(StagingRegister.Caller.entries.size, again.size)
        assertNull(again[0].uri)
        assertEquals("content://u/p1", again[1].uri)
        assertEquals("a,b\t%c.ogg", again[0].finalName)
        assertEquals(listOf("in,1.ogg", "in 2.ogg"), again[0].mergeInputs)
        assertTrue(reg.update("p0", durable = true) { it.copy(state = StagingRegister.State.STAGED, uri = "content://u/x") })
        assertEquals("content://u/x", reg.find("p0")!!.uri)
        assertTrue(reg.remove("p0", durable = true))
        assertEquals(StagingRegister.Caller.entries.size - 1, reg.rows().size)
    }

    @Test
    fun `M2 - an unreadable register refuses every write and keeps every row`() {
        val f = java.io.File(tmp.root, "r.tsv")
        val reg = StagingRegister(f)
        reg.put(row("p1"), durable = true); reg.put(row("p2"), durable = true)
        val before = f.readText()
        StagingRegister.readForTest = { throw java.io.IOException("disk glitch") }
        // Two consecutive failures (the third would move the file aside: the Kotlin L2 test).
        assertFalse(reg.put(row("p3"), durable = true))
        assertFalse(reg.remove("p1", durable = true))
        StagingRegister.readForTest = null
        assertEquals(before, f.readText())
    }

    @Test
    fun `a line this version cannot read is kept on every rewrite`() {
        val f = java.io.File(tmp.root, "r.tsv")
        f.writeText("v9\tsomething\tfrom\ta newer build")
        val reg = StagingRegister(f)
        assertTrue(reg.put(row("p1"), durable = true))
        assertTrue(f.readText().contains("v9\tsomething\tfrom\ta newer build"))
        assertEquals(1, reg.rows().size)
    }

    @Test
    fun `a round-1 row (keyed by its URI) still reads, as STAGED`() {
        val f = java.io.File(tmp.root, "r.tsv")
        val enc = { s: String -> java.net.URLEncoder.encode(s, "UTF-8") }
        f.writeText(listOf("content://u/old", "content://tree", "5", "CALL", "pOld", "a.ogg", "9", "/x/old", "").joinToString("\t") { enc(it) })
        val r = StagingRegister(f).rows().single()
        assertEquals("pOld", r.publishId)
        assertEquals(StagingRegister.State.STAGED, r.state)
        assertEquals(".a.cvpart.ogg", r.hiddenName)
    }

    @Test
    fun `the stop path writes non-durably and hands the fsync to NoteSync`() {
        StagingNote.onSyncForTest = { inline++ }
        NoteSync.runForTest = { _, task -> task() }
        NoteSync.onSyncForTest = { later += it }
        val reg = StagingRegister(java.io.File(tmp.root, "r.tsv"))
        reg.put(row("p1"), durable = false)
        assertEquals(0, inline)
        assertEquals(1, later.size)
        reg.put(row("p2", StagingRegister.Caller.WAITING), durable = true)
        assertEquals(1, inline)
    }

    @Test
    fun `M3 - a row needs work only when old enough, past its backoff and not live here`() {
        val r = row("p1").copy(createdAt = 0L)
        val day = StagingLeftoverSweep.MIN_AGE_MS
        assertFalse("too young", StagingRegister.needsWork(r, day - 1, day, emptySet()))
        assertTrue(StagingRegister.needsWork(r, day + 1, day, emptySet()))
        assertFalse("a publish running here", StagingRegister.needsWork(r, day + 1, day, setOf("p1")))
        assertFalse("backing off", StagingRegister.needsWork(r.copy(nextJudgeAt = day + 1_000), day + 1, day, emptySet()))
        assertEquals(listOf(3_600_000L, 3_600_000L, 21_600_000L, 86_400_000L, 86_400_000L), (0..4).map { StagingRegister.backoffMs(it) })
    }

    @Test
    fun `Kotlin L2 - three failed reads move the broken file aside and start a fresh register, with one line`() {
        val f = java.io.File(tmp.root, "r.tsv")
        val reg = StagingRegister(f)
        reg.put(row("p1"), durable = true)
        val lines = ArrayList<String>()
        StagingRegister.onBroken = { lines += it.render() }
        var now = 1_000_000L
        StagingRegister.clock = { now }
        StagingRegister.readForTest = { throw java.io.IOException("unreadable") }
        assertNull(reg.rowsOrNull())
        assertNull("a burst inside one publish counts once", reg.rowsOrNull())
        assertNull(reg.rowsOrNull())
        now += StagingRegister.FAIL_SPACING_MS
        assertNull("the second spaced failure", reg.rowsOrNull())
        assertTrue(f.exists())
        now += StagingRegister.FAIL_SPACING_MS
        // The third spaced failure (the count is on disk, so across process starts) moves it aside, carrying the readable rows.
        assertEquals(listOf("p1"), reg.rowsOrNull()!!.map { it.publishId })
        StagingRegister.readForTest = null
        StagingRegister.clock = { System.currentTimeMillis() }
        assertTrue(tmp.root.listFiles()!!.any { it.name.startsWith("publish-register.broken-") })
        assertTrue(reg.put(row("p2"), durable = true))
        assertEquals(listOf("p1", "p2"), reg.rows().map { it.publishId })
        assertEquals(1, lines.size)
        StagingRegister.onBroken = null
    }

    @Test
    fun `a successful read resets the failure count`() {
        val f = java.io.File(tmp.root, "r.tsv")
        val reg = StagingRegister(f)
        reg.put(row("p1"), durable = true)
        var now = 1_000_000L
        StagingRegister.clock = { now }
        StagingRegister.readForTest = { throw java.io.IOException("unreadable") }
        assertNull(reg.rowsOrNull()); now += StagingRegister.FAIL_SPACING_MS; assertNull(reg.rowsOrNull())
        StagingRegister.readForTest = null
        assertEquals(1, reg.rows().size)
        now += StagingRegister.FAIL_SPACING_MS
        StagingRegister.readForTest = { throw java.io.IOException("unreadable") }
        assertNull("the count started again", reg.rowsOrNull())
        StagingRegister.readForTest = null
        StagingRegister.clock = { System.currentTimeMillis() }
        assertTrue(f.exists())
    }
}
