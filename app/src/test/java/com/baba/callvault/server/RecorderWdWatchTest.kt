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

/** The recorder's Wireless-debugging watch and its ring of records (BabApps #454, G04-A round 6): no phone, a stand-in for every read. */
class RecorderWdWatchTest {
    @get:Rule val tmp = TemporaryFolder()

    private class FakePhone : WdWatchPhone {
        var value = 1
        var boot = 5
        var wall = 1_000_000_000_000L
        var observerCause: String? = null
        var onChange: (() -> Unit)? = null
        var connected = false
        var shutdown = false
        var ownWrite = -1
        var focus = "shade"
        var adbmgr = "none"
        val queue = ArrayList<Pair<Long, () -> Unit>>()
        override fun readValue() = value
        override fun bootCount() = boot
        override fun wallMs() = wall
        override fun elapsedMs() = wall - 999_000_000_000L
        override fun lookAround(atEpochMs: Long) = focus to adbmgr
        override fun appProcessAlive() = connected
        override fun appConnected() = connected
        override fun shutdownRequested() = shutdown
        override fun ownWriteRecent(value: Int) = ownWrite == value
        override fun registerObserver(onChange: () -> Unit): String? { this.onChange = onChange; return observerCause }
        override fun postDelayed(delayMs: Long, job: () -> Unit) { queue.add(delayMs to job) }
        /** Runs the next queued job whose delay is [delayMs]. */
        fun tick(delayMs: Long) { val i = queue.indexOfFirst { it.first == delayMs }; val job = queue.removeAt(i).second; wall += delayMs; job() }
    }

    private fun log(dir: File = tmp.newFolder(), max: Int = 64) = WdWatchLog(listOf(dir, tmp.newFolder()), maxRecords = max)

    @Test
    fun `a record survives the line format and a damaged or other-version line is no record`() {
        val r = WdWatchRecord(7, 5, WdWatchRecord.Kind.CHANGE, 0, 1234567890123L, 99L, "pkg:ab12cd34", "net", ours = true, appAlive = false, shutdown = true, mode = "poll")
        assertEquals(r, WdWatchRecord.parse(r.encode()))
        assertNull(WdWatchRecord.parse("v2;7;5;CHANGE;0;wallAt=1;el=1;na;na;0;0;0;poll"))
        assertNull(WdWatchRecord.parse("v1;7;5;CHANGE"))
        assertNull(WdWatchRecord.parse(null))
        assertFalse("no name, number or SSID is in a line", r.encode().contains("wall=")) // wallAt= is the key the log redactor leaves alone
    }

    @Test
    fun `start writes a START record with the value and the mode, and the answer opens with a header`() {
        val phone = FakePhone(); val w = RecorderWdWatch(phone, log())
        w.start()
        val answer = w.since(5, 0)
        assertEquals("v1;H;5;1;observer", answer[0])
        assertEquals(WdWatchRecord.Kind.START, WdWatchRecord.parse(answer[1])!!.kind)
        assertEquals(1, WdWatchRecord.parse(answer[1])!!.value)
    }

    @Test
    fun `a change heard by the observer is recorded with the focus, the system line, the shutdown flag and the own-write flag`() {
        val phone = FakePhone(); val w = RecorderWdWatch(phone, log()); w.start()
        phone.value = 0; phone.shutdown = true; phone.ownWrite = 0; phone.adbmgr = "net"; phone.focus = "asleep"
        phone.onChange!!.invoke()
        val c = w.since(5, 1).map { WdWatchRecord.parse(it) }.filterNotNull().single()
        assertEquals(WdWatchRecord.Kind.CHANGE, c.kind); assertEquals(0, c.value)
        assertTrue(c.shutdown && c.ours); assertEquals("net", c.adbmgr); assertEquals("asleep", c.focus)
    }

    @Test
    fun `a callback with the value unchanged records nothing`() {
        val phone = FakePhone(); val w = RecorderWdWatch(phone, log()); w.start()
        phone.onChange!!.invoke()
        assertEquals(1, w.since(5, 0).size - 1)
    }

    @Test
    fun `an observer that cannot be registered falls back to polling, says why, and records the mode`() {
        val phone = FakePhone(); phone.observerCause = "SecurityException: no permission"
        val said = ArrayList<String>()
        val w = RecorderWdWatch(phone, log()) { said.add(it) }; w.start()
        assertEquals("poll", w.mode)
        assertTrue(said.toString(), said.single().contains("SecurityException"))
        assertEquals("v1;H;5;1;poll", w.since(5, 0)[0])
        phone.value = 0
        phone.tick(RecorderWdWatch.POLL_MS)
        assertEquals(WdWatchRecord.Kind.CHANGE, WdWatchRecord.parse(w.since(5, 1)[1])!!.kind)
    }

    @Test
    fun `the poll rests while the app is connected, its own watch covers it`() {
        val phone = FakePhone(); phone.observerCause = "x"; phone.connected = true
        val w = RecorderWdWatch(phone, log()); w.start()
        phone.value = 0
        phone.tick(RecorderWdWatch.POLL_MS)
        assertEquals(0, w.since(5, 1).size - 1)
        phone.connected = false
        phone.tick(RecorderWdWatch.POLL_MS)
        assertEquals(1, w.since(5, 1).size - 1)
    }

    @Test
    fun `a heartbeat is written every fifteen minutes and never more often`() {
        val phone = FakePhone(); val w = RecorderWdWatch(phone, log()); w.start()
        assertEquals(1, phone.queue.size) // observer mode: only the heartbeat is scheduled
        assertEquals(15 * 60 * 1000L, phone.queue.single().first)
        phone.tick(RecorderWdWatch.HEARTBEAT_MS)
        val kinds = w.since(5, 0).drop(1).map { WdWatchRecord.parse(it)!!.kind }
        assertEquals(listOf(WdWatchRecord.Kind.START, WdWatchRecord.Kind.HEARTBEAT), kinds)
        assertEquals(1, phone.queue.size)
    }

    @Test
    fun `the heartbeat also catches a change the observer missed`() {
        val phone = FakePhone(); val w = RecorderWdWatch(phone, log()); w.start()
        phone.value = 0
        phone.tick(RecorderWdWatch.HEARTBEAT_MS)
        assertEquals(listOf(WdWatchRecord.Kind.START, WdWatchRecord.Kind.CHANGE, WdWatchRecord.Kind.HEARTBEAT), w.since(5, 0).drop(1).map { WdWatchRecord.parse(it)!!.kind })
    }

    @Test
    fun `the ring holds at most sixty-four records per file and keeps rising sequence numbers`() {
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
    fun `an answer is cut at sixty-four lines, the newest kept, and another boot's records are all returned`() {
        val l = log(max = 500)
        repeat(100) { n -> l.append { WdWatchRecord(it, 5, WdWatchRecord.Kind.HEARTBEAT, 1, n.toLong(), 0) } }
        assertEquals(64, l.since(5, 0).size)
        assertEquals(100L, l.since(5, 0).last().seq)
        assertEquals(64, l.since(6, 99).size)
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
}
