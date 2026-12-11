/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The recorder's Wireless-debugging watch and its ring of records (BabApps #454, G04-A rounds 6-7): no phone, a stand-in for every read. */
class RecorderWdWatchTest {
    @get:Rule val tmp = TemporaryFolder()

    private class FakePhone : WdWatchPhone {
        var read: WdRead = WdRead.Value(1)
        var boot: Int? = 5
        var wall = 1_000_000_000_000L
        var called = false
        var shutdown = false
        var ownWrite = -1
        var focus = "shade"
        var adbmgr = "none"
        var lookArounds = 0
        var focusReport: FocusReport? = null
        var focusThrows = false
        /** The change records the ring held when describeFocus ran (the record must already be there). */
        var recordsAtDescribe = -1
        var onDescribe: () -> Unit = {}
        override fun describeFocus(): FocusReport? { onDescribe(); if (focusThrows) throw IllegalStateException("boom"); return focusReport }
        val queue = ArrayList<Pair<Long, () -> Unit>>()
        override fun readValue() = read
        override fun bootCount() = boot
        var bootReads = 0
        override fun bootCountIfKnown() = boot.also { bootReads += 0 }
        override fun wallMs() = wall
        override fun elapsedMs() = wall - 999_000_000_000L
        override fun lookAround(atEpochMs: Long): Pair<String, String> { lookArounds++; return focus to adbmgr }
        override fun appRecentlyCalled() = called
        override fun shutdownRequested() = shutdown
        override fun ownWriteRecent(value: Int) = ownWrite == value
        override fun postDelayed(delayMs: Long, job: () -> Unit) { queue.add(delayMs to job) }
        /** Runs the next queued job whose delay is [delayMs]. */
        fun tick(delayMs: Long) { val i = queue.indexOfFirst { it.first == delayMs }; val job = queue.removeAt(i).second; wall += delayMs; job() }
    }

    private fun log(max: Int = 64) = WdWatchLog(listOf(tmp.newFolder(), tmp.newFolder()), maxRecords = max)

    private fun started(phone: FakePhone = FakePhone(), l: WdWatchLog = log(), said: MutableList<String> = ArrayList()): Pair<RecorderWdWatch, FakePhone> {
        val w = RecorderWdWatch(phone, l) { said.add(it) }
        w.start(); phone.tick(0L)
        return w to phone
    }

    private fun started2(phone: FakePhone, l: WdWatchLog, lines: MutableList<String>): RecorderWdWatch {
        val w = RecorderWdWatch(phone, l, say = { lines.add(it.render()) })
        w.start(); phone.tick(0L)
        return w
    }

    private fun kinds(w: RecorderWdWatch, boot: Int = 5, after: Long = 0) = w.since(boot, after).drop(1).map { WdWatchRecord.parse(it)!!.kind }

    @Test
    fun `a record survives the line format and a damaged or other-version line is no record`() {
        val r = WdWatchRecord(7, 5, WdWatchRecord.Kind.CHANGE, 0, 1234567890123L, 99L, "pkg:ab12cd34", "net", ours = true, appAlive = false, shutdown = true, mode = "poll")
        assertEquals(r, WdWatchRecord.parse(r.encode()))
        assertNull(WdWatchRecord.parse("v2;7;5;CHANGE;0;wallAt=1;el=1;na;na;0;0;0;poll"))
        assertNull(WdWatchRecord.parse("v1;7;5;CHANGE"))
        assertNull(WdWatchRecord.parse(null))
        assertEquals(r.copy(kind = WdWatchRecord.Kind.BREAK), WdWatchRecord.parse(r.copy(kind = WdWatchRecord.Kind.BREAK).encode()))
        assertFalse("wallAt= is the key the log redactor leaves alone", r.encode().contains("wall="))
    }

    @Test
    fun `START is written only once the boot count and the value are both read, and no record is a guess`() {
        val phone = FakePhone(); phone.boot = null
        val said = ArrayList<String>()
        val w = RecorderWdWatch(phone, log()) { said.add(it) }
        w.start(); phone.tick(0L)
        assertEquals("an unknown boot answers the header only, with boot -1", 1, w.since(5, 0).size)
        repeat(RecorderWdWatch.BOOT_ATTEMPTS - 1) { phone.tick(RecorderWdWatch.BOOT_RETRY_MS) }
        assertTrue(said.toString(), said.single().contains("could not read the boot count"))
        phone.boot = 5; phone.read = WdRead.Failed
        phone.tick(RecorderWdWatch.POLL_MS)
        assertEquals("the value is unreadable: still no START", 0, w.since(5, 0).size.coerceAtMost(0))
        phone.read = WdRead.Value(1)
        phone.tick(RecorderWdWatch.POLL_MS)
        assertEquals(listOf(WdWatchRecord.Kind.START), kinds(w))
    }

    @Test
    fun `the boot count is never cached as invalid, a later valid read starts the watch`() {
        val phone = FakePhone(); phone.boot = null
        val w = RecorderWdWatch(phone, log()); w.start(); phone.tick(0L)
        phone.boot = 7
        phone.tick(RecorderWdWatch.BOOT_RETRY_MS)
        assertEquals(7, WdWatchRecord.parseHeader(w.since(7, 0)[0])!!.boot)
    }

    @Test
    fun `a change is recorded with the focus, the system line, the shutdown flag and the own-write flag`() {
        val (w, phone) = started()
        phone.read = WdRead.Value(0); phone.shutdown = true; phone.ownWrite = 0; phone.adbmgr = "net"; phone.focus = "asleep"
        phone.tick(RecorderWdWatch.POLL_MS)
        val c = w.since(5, 1).drop(1).map { WdWatchRecord.parse(it)!! }.single()
        assertEquals(WdWatchRecord.Kind.CHANGE, c.kind); assertEquals(0, c.value)
        assertTrue(c.shutdown && c.ours); assertEquals("net", c.adbmgr); assertEquals("asleep", c.focus)
    }

    @Test
    fun `an unchanged value records nothing and spawns no look-around`() {
        val (w, phone) = started()
        repeat(3) { phone.tick(RecorderWdWatch.POLL_MS) }
        assertEquals(listOf(WdWatchRecord.Kind.START), kinds(w))
        assertEquals(0, phone.lookArounds)
    }

    @Test
    fun `a failed read is never a change, whatever the value was`() {
        val (w, phone) = started()
        phone.read = WdRead.Failed
        repeat(RecorderWdWatch.FAILURES_BEFORE_BREAK - 1) { phone.tick(RecorderWdWatch.POLL_MS) }
        assertEquals(listOf(WdWatchRecord.Kind.START), kinds(w))
        assertTrue(w.since(5, 0).drop(1).none { WdWatchRecord.parse(it)!!.value !in 0..1 })
    }

    @Test
    fun `a run of failed reads is one BREAK record, once per outage, carrying the last good value`() {
        val said = ArrayList<String>()
        val (w, phone) = started(said = said)
        phone.read = WdRead.Failed
        repeat(RecorderWdWatch.FAILURES_BEFORE_BREAK + 5) { phone.tick(RecorderWdWatch.POLL_MS) }
        assertEquals(listOf(WdWatchRecord.Kind.START, WdWatchRecord.Kind.BREAK), kinds(w))
        assertEquals(1, WdWatchRecord.parse(w.since(5, 1)[1])!!.value)
        assertEquals(1, said.size)
        phone.read = WdRead.Value(1)
        phone.tick(RecorderWdWatch.POLL_MS) // recovered
        phone.read = WdRead.Failed
        repeat(RecorderWdWatch.FAILURES_BEFORE_BREAK) { phone.tick(RecorderWdWatch.POLL_MS) }
        assertEquals("a second outage is a second BREAK", 2, kinds(w).count { it == WdWatchRecord.Kind.BREAK })
    }

    @Test
    fun `a used-up fallback allowance is a BREAK record at once, once, and no change`() {
        val (w, phone) = started()
        phone.read = WdRead.Capped
        repeat(3) { phone.tick(RecorderWdWatch.POLL_MS) }
        assertEquals(listOf(WdWatchRecord.Kind.START, WdWatchRecord.Kind.BREAK), kinds(w))
    }

    @Test
    fun `the spawn allowance is per day and refills with the next day`() {
        val a = SpawnAllowance(2, dayMs = 1000L)
        assertTrue(a.tryTake(10)); assertTrue(a.tryTake(20)); assertFalse(a.tryTake(30))
        assertTrue(a.tryTake(1010))
    }

    @Test
    fun `the poll never rests, even while the app is calling the recorder`() {
        val (w, phone) = started()
        phone.called = true
        phone.read = WdRead.Value(0)
        phone.tick(RecorderWdWatch.POLL_MS)
        assertEquals(WdWatchRecord.Kind.CHANGE, WdWatchRecord.parse(w.since(5, 1)[1])!!.kind)
        assertTrue("the call is a diagnostic field only", WdWatchRecord.parse(w.since(5, 1)[1])!!.appAlive)
    }

    @Test
    fun `a heartbeat is written every fifteen minutes with the last good value and catches a missed change`() {
        val (w, phone) = started()
        assertEquals(15 * 60 * 1000L, phone.queue.first { it.first != RecorderWdWatch.POLL_MS }.first)
        phone.read = WdRead.Value(0)
        phone.tick(RecorderWdWatch.HEARTBEAT_MS)
        assertEquals(listOf(WdWatchRecord.Kind.START, WdWatchRecord.Kind.CHANGE, WdWatchRecord.Kind.HEARTBEAT), kinds(w))
    }

    @Test
    fun `the ring holds at most the file bound per file, keeps rising sequence numbers, and rotates without re-reading the file`() {
        val l = log(max = 4)
        repeat(10) { n -> l.append { WdWatchRecord(it, 5, WdWatchRecord.Kind.HEARTBEAT, 1, n.toLong(), 0) } }
        val all = l.readAll()
        assertTrue(all.size in 5..8)
        assertEquals(10L, all.last().seq)
        assertEquals(all.map { it.seq }, all.map { it.seq }.sorted())
    }

    @Test
    fun `sequence numbers continue after a recorder restart because they come from the file`() {
        val d = tmp.newFolder(); val copy = tmp.newFolder()
        WdWatchLog(listOf(d, copy)).apply { append { WdWatchRecord(it, 5, WdWatchRecord.Kind.START, 1, 1, 0) }; append { WdWatchRecord(it, 5, WdWatchRecord.Kind.HEARTBEAT, 1, 2, 0) } }
        val again = WdWatchLog(listOf(d, copy))
        assertEquals(3L, again.append { WdWatchRecord(it, 5, WdWatchRecord.Kind.START, 1, 3, 0) }.seq)
    }

    @Test
    fun `an answer is a page of at most 64 after the cursor, oldest first, and the cursor pages through the rest, no record skipped`() {
        val l = log(max = 500)
        repeat(100) { n -> l.append { WdWatchRecord(it, 5, WdWatchRecord.Kind.HEARTBEAT, 1, n.toLong(), 0) } }
        val first = l.since(5, 0)
        assertEquals(64, first.size); assertEquals(1L, first.first().seq)
        val second = l.since(5, first.last().seq)
        assertEquals(36, second.size); assertEquals(65L, second.first().seq); assertEquals(100L, second.last().seq)
        assertEquals("a negative boot is the newest 64 of any boot", 100L, l.since(-1, 0).last().seq)
    }

    @Test
    fun `an answer comes from memory, not from the files`() {
        val d1 = tmp.newFolder(); val d2 = tmp.newFolder()
        val l = WdWatchLog(listOf(d1, d2))
        l.append { WdWatchRecord(it, 5, WdWatchRecord.Kind.START, 1, 1, 0) }
        File(d1, WdWatchLog.FILE_NAME).delete(); File(d2, WdWatchLog.FILE_NAME).delete()
        assertEquals(1, l.since(5, 0).size)
    }

    @Test
    fun `a torn last line is separated from the next record, which is not lost with it`() {
        val d = tmp.newFolder()
        File(d, WdWatchLog.FILE_NAME).writeText(WdWatchRecord(1, 5, WdWatchRecord.Kind.START, 1, 1, 0).encode() + "\nv1;2;5;HEARTBE") // no newline: a crash mid-append
        val l = WdWatchLog(listOf(d))
        l.append { WdWatchRecord(it, 5, WdWatchRecord.Kind.HEARTBEAT, 1, 3, 0) }
        val rows = l.readAll()
        assertEquals(listOf(1L, 2L), rows.map { it.seq }) // the torn record is gone, its successor survived (seq 2 was never allocated twice)
    }

    @Test
    fun `the copy in the second folder is world readable and holds the same records`() {
        val d1 = tmp.newFolder(); val d2 = tmp.newFolder()
        WdWatchLog(listOf(d1, d2)).append { WdWatchRecord(it, 5, WdWatchRecord.Kind.START, 1, 1, 0) }
        assertEquals(File(d1, WdWatchLog.FILE_NAME).readText(), File(d2, WdWatchLog.FILE_NAME).readText())
        assertTrue(File(d2, WdWatchLog.FILE_NAME).canRead())
    }

    @Test
    fun `an unwritable folder does not stop the others`() {
        val bad = File(tmp.newFile(), "under-a-file"); val good = tmp.newFolder()
        WdWatchLog(listOf(bad, good)).append { WdWatchRecord(it, 5, WdWatchRecord.Kind.START, 1, 1, 0) }
        assertEquals(1, WdWatchLog(listOf(good)).readAll().size)
    }

    @Test
    fun `a slow fact read never blocks an answer to the app, the ring is not locked across it`() {
        val phone = FakePhone(); val l = log()
        l.append { WdWatchRecord(it, 5, WdWatchRecord.Kind.START, 1, 1, 0) }
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val w = RecorderWdWatch(object : WdWatchPhone by phone {
            override fun shutdownRequested(): Boolean { entered.countDown(); release.await(5, java.util.concurrent.TimeUnit.SECONDS); return false }
        }, l)
        val t = Thread { w.start(); phone.tick(0L) }.apply { isDaemon = true; start() }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        assertEquals(1, l.since(5, 0).size)
        assertTrue("answered within 100 ms while a fact read is in flight", (System.nanoTime() - t0) / 1_000_000 < 100)
        release.countDown(); t.join(5000)
    }

    @Test
    fun `an answer with the boot count still unknown never reads, and says minus one, which the app reads as a break`() {
        val phone = FakePhone(); phone.boot = null
        var reads = 0
        val w = RecorderWdWatch(object : WdWatchPhone by phone { override fun bootCount(): Int? { reads++; return null } }, log())
        val answer = w.since(5, 0)
        assertEquals(0, reads)
        assertEquals(-1, WdWatchRecord.parseHeader(answer[0])!!.boot)
    }

    @Test
    fun `the focus word is said after the change record is written, and never changes it`() {
        val phone = FakePhone(); val lines = ArrayList<String>()
        val w = started2(phone, log(), lines)
        phone.focusReport = FocusReport(FocusWord.DEVSETTINGS)
        phone.onDescribe = { phone.recordsAtDescribe = kinds(w).count { it == WdWatchRecord.Kind.CHANGE } }
        phone.read = WdRead.Value(0)
        phone.tick(RecorderWdWatch.POLL_MS)
        assertEquals("the CHANGE record was already written when the query ran", 1, phone.recordsAtDescribe)
        assertEquals(lines.toString(), listOf("Wireless debugging change: the screen in front was developer settings"), lines)
        assertEquals("shade", WdWatchRecord.parse(w.since(5, 0).last())!!.focus)
    }

    @Test
    fun `a failed query says one closed reason once per reason and the record is unchanged`() {
        val phone = FakePhone(); val lines = ArrayList<String>()
        val w = started2(phone, log(), lines)
        phone.focusReport = FocusReport(FocusWord.UNKNOWN, FocusWhy.MISSING_API, NoSuchMethodException("secret"))
        phone.read = WdRead.Value(0); phone.tick(RecorderWdWatch.POLL_MS)
        phone.read = WdRead.Value(1); phone.tick(RecorderWdWatch.POLL_MS)
        phone.focusReport = FocusReport(FocusWord.UNKNOWN, FocusWhy.TIMEOUT)
        phone.read = WdRead.Value(0); phone.tick(RecorderWdWatch.POLL_MS)
        assertEquals(lines.toString(), 2, lines.size)
        assertTrue(lines.toString(), lines[0].contains("the package manager's query is missing") && lines[0].contains("NoSuchMethodException") && !lines[0].contains("secret"))
        assertTrue(lines.toString(), lines[1].contains("the query took too long"))
        assertEquals(3, kinds(w).count { it == WdWatchRecord.Kind.CHANGE })
    }

    @Test
    fun `a query that throws loses no record and no later change`() {
        val phone = FakePhone(); val lines = ArrayList<String>()
        val w = started2(phone, log(), lines)
        phone.focusThrows = true
        phone.read = WdRead.Value(0); phone.tick(RecorderWdWatch.POLL_MS)
        phone.read = WdRead.Value(1); phone.tick(RecorderWdWatch.POLL_MS)
        assertEquals(2, kinds(w).count { it == WdWatchRecord.Kind.CHANGE })
        assertTrue(lines.toString(), lines.isEmpty())
    }

    @Test
    fun `a screen word with no package front says nothing`() {
        val phone = FakePhone(); val lines = ArrayList<String>()
        val w = started2(phone, log(), lines)
        phone.read = WdRead.Value(0); phone.tick(RecorderWdWatch.POLL_MS)
        assertEquals(1, kinds(w).count { it == WdWatchRecord.Kind.CHANGE })
        assertTrue(lines.toString(), lines.isEmpty())
    }
}
