/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.RecorderStartupLog.Parsed
import com.baba.callvault.server.RecorderStartupLog.Stage
import com.baba.callvault.server.RecorderStartupTrace.FailureClass
import com.baba.callvault.server.RecorderStartupTrace.Mark
import com.baba.callvault.utils.safelog.templates.RecorderLines
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** W3-G06 §5.3 (a) (#277): the start-up ring (skeleton, flush, bound, torn lines) and the app's watermark. */
class RecorderStartupLogTest {
    @get:Rule val tmp = TemporaryFolder()

    @Before fun before() = RecorderStartupLog.forgetForTest()
    @After fun after() = RecorderStartupLog.forgetForTest()

    private fun record(epoch: Long = 1L, pid: Int = 10, cls: String = "java.lang.IllegalStateException", frames: Int = 9, ours: List<String> = listOf("server.RecorderServer.main"), first: String = "android.os.Looper.prepareMainLooper") =
        RecorderStartupLog.Record(epoch, "boot-1", pid, Stage.MAIN, cls, frames, ours, first)

    @Test
    fun `a record round-trips through its line`() {
        val r = record()
        assertEquals(Parsed.Good(r), RecorderStartupLog.parseLine(RecorderStartupLog.format(r)))
    }

    @Test
    fun `the skeleton keeps counts and code names and never the message`() {
        val t = IllegalStateException("secret message with /data/path 123")
        val r = RecorderStartupLog.recordOf(t, Stage.UNCAUGHT, 5L, "b", 7)
        val line = RecorderStartupLog.format(r)
        assertFalse(line.contains("secret"))
        assertFalse(line.contains("/data/path"))
        assertEquals(t.stackTrace.size, r.frames)
        assertTrue(r.first.isNotEmpty())
        assertTrue(line.startsWith("v1;5;b;7;uncaught;java.lang.IllegalStateException;frames="))
    }

    @Test
    fun `a failure with no frame of ours still has its count and first framework frame`() {
        val r = RecorderStartupLog.recordOf(RuntimeException("x"), Stage.MAIN, 1L, "b", 1)
        assertTrue("no frame of ours in a unit test run", r.ours.isEmpty() || r.ours.all { it.isNotEmpty() })
        assertTrue(r.frames > 0)
        assertTrue(r.first.isNotEmpty())
    }

    @Test
    fun `torn and foreign lines are unparsed, never skipped`() {
        val good = RecorderStartupLog.format(record())
        assertTrue(RecorderStartupLog.parseLine(good.take(30)) is Parsed.Unparsed)
        assertTrue(RecorderStartupLog.parseLine("v2;" + good.removePrefix("v1;")) is Parsed.Unparsed)
        assertTrue(RecorderStartupLog.parseLine("garbage") is Parsed.Unparsed)
        assertEquals(30, (RecorderStartupLog.parseLine(good.take(30)) as Parsed.Unparsed).bytes)
    }

    @Test
    fun `append flushes the line to the file and the sync is bounded`() {
        val f = tmp.newFile("ring")
        val parked = Object()
        val started = System.nanoTime()
        val w = RecorderStartupLog.append(f, "line-1") { synchronized(parked) { runCatching { parked.wait(5_000) } } }
        assertEquals(RecorderStartupLog.Write.WRITTEN, w)
        assertEquals("line-1\n", f.readText())
        // A sync that never finishes does not hold the handler for more than its join (ratio, not wall time: far under the 5 s the sync waits).
        assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000)
        synchronized(parked) { parked.notifyAll() }
    }

    @Test
    fun `the ring keeps whole lines and stays within 16 KB, dropping the oldest`() {
        val f = tmp.newFile("ring2")
        val lines = (1..400).map { "v1;$it;boot;1;main;c;frames=1;ours=;first=" + "x".repeat(60) }
        lines.forEach { RecorderStartupLog.append(f, it) { } }
        val text = f.readText()
        assertTrue(text.length <= RecorderStartupLog.MAX_BYTES)
        val kept = text.lines().filter { it.isNotEmpty() }
        assertEquals("the newest line is last", lines.last(), kept.last())
        assertTrue("whole lines only", kept.all { it in lines })
        assertFalse("the oldest is gone", kept.contains(lines.first()))
    }

    @Test
    fun `an unwritable ring answers unwritable`() {
        val dir = tmp.newFolder("a-directory") // a directory cannot be opened for writing
        assertEquals(RecorderStartupLog.Write.UNWRITABLE, RecorderStartupLog.append(dir, "x") { })
        assertEquals(RecorderStartupLog.UNWRITABLE, RecorderStartupLog.dump(File(tmp.root, "absent")))
    }

    @Test
    fun `no record yet answers none`() {
        assertEquals(RecorderStartupLog.NONE, RecorderStartupLog.dump(File(tmp.root, "never")))
    }

    // ---- the app's half ----

    private fun lineFor(epoch: Long, pid: Int, cls: String = "java.lang.SecurityException") = RecorderStartupLog.format(record(epoch = epoch, pid = pid, cls = cls))

    private fun decide(text: String?, mark: Mark? = null, torn: Int = 0, unwritable: Boolean = false, unavailable: Boolean = false) =
        RecorderStartupTrace.decide(text, mark, torn, unwritable, unavailable)

    @Test
    fun `the newest record is said once and the watermark moves to it`() {
        val text = lineFor(1, 10) + "\n" + lineFor(2, 11) + "\n"
        val (v, _) = decide(text)
        assertEquals(1, v.lines.size)
        assertEquals(RecorderLines.ST_FAILED, v.lines[0].template)
        assertEquals(Mark(2, 11), v.mark)
        assertTrue("the older one is counted", v.lines[0].render().endsWith("older=1"))
        assertEquals(RecorderStartupTrace.FrameOwner.ANDROID_OS, RecorderStartupTrace.FrameOwner.of("android.os.Looper.prepareMainLooper"))
        assertEquals(RecorderStartupTrace.FrameOwner.NONE, RecorderStartupTrace.FrameOwner.of(""))
        val (again, _) = decide(text, v.mark)
        assertTrue("already said: nothing", again.lines.isEmpty())
    }

    @Test
    fun `a newer record after the watermark is said`() {
        val first = lineFor(1, 10)
        val (v1, _) = decide(first + "\n")
        val (v2, _) = decide(first + "\n" + lineFor(3, 12) + "\n", v1.mark)
        assertEquals(Mark(3, 12), v2.mark)
        assertEquals(1, v2.lines.size)
    }

    @Test
    fun `a torn last line is told as unparsed, never moves the watermark and the next good line still does`() {
        val good = lineFor(1, 10)
        val torn = lineFor(2, 11).take(25)
        val (v1, _) = decide(good + "\n" + torn)
        assertEquals("the good line and the torn one", 2, v1.lines.size)
        assertEquals(RecorderLines.ST_UNPARSED, v1.lines[1].template)
        assertEquals("the watermark stays on the good line", Mark(1, 10), v1.mark)
        val (v2, _) = decide(good + "\n" + torn, v1.mark, v1.unparsedSaidBytes)
        assertTrue("the same torn line is not told again", v2.lines.isEmpty())
        val (v3, _) = decide(good + "\n" + torn + "\n" + lineFor(4, 13) + "\n", v2.mark, v2.unparsedSaidBytes)
        assertEquals(Mark(4, 13), v3.mark)
    }

    @Test
    fun `an old recorder's null answer says not available once`() {
        val (v, said) = decide(null)
        assertEquals(RecorderLines.ST_UNAVAILABLE, v.lines.single().template)
        assertTrue(said)
        assertTrue(decide("", unavailable = true).first.lines.isEmpty())
    }

    @Test
    fun `none says nothing, unwritable says once`() {
        assertTrue(decide(RecorderStartupLog.NONE).first.lines.isEmpty())
        val (v, _) = decide(RecorderStartupLog.UNWRITABLE)
        assertEquals(RecorderLines.ST_UNWRITABLE, v.lines.single().template)
        assertTrue(decide(RecorderStartupLog.UNWRITABLE, unwritable = true).first.lines.isEmpty())
    }

    @Test
    fun `the failure class is a closed word`() {
        assertEquals(FailureClass.SECURITY, FailureClass.of("java.lang.SecurityException"))
        assertEquals(FailureClass.NOT_MAPPED, FailureClass.of("com.vendor.SecretException"))
        val line = decide(lineFor(1, 10, cls = "com.vendor.SecretException")).first.lines.single().render()
        assertFalse(line.contains("vendor"))
        assertNull(null)
    }

    // ---- G06-D r1 ----

    @Test
    fun `a failure while the recorder starts is written, one after it started is not told as a start-up failure`() {
        val f = tmp.newFile("phase")
        val boom = IllegalStateException("x")
        assertEquals(RecorderStartupLog.Write.WRITTEN, RecorderStartupLog.recordFailure(Stage.MAIN, boom, 1, 2, f))
        val before = f.readText()
        RecorderStartupLog.markStarted()
        RecorderStartupLog.recordFailure(Stage.DELIVERY, boom, 1, 2, f)
        RecorderStartupLog.recordFailure(Stage.UNCAUGHT, boom, 1, 2, f)
        assertEquals("nothing is added once the recorder started", before, f.readText())
    }

    @Test
    fun `the uncaught handler records while starting, stays silent after, and always runs the previous handler`() {
        val f = tmp.newFile("handler")
        val saved = Thread.getDefaultUncaughtExceptionHandler()
        val seen = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, _ -> seen.incrementAndGet() }
            RecorderStartupLog.install(1, 2, f)
            val handler = Thread.getDefaultUncaughtExceptionHandler()!!
            handler.uncaughtException(Thread.currentThread(), IllegalStateException("a"))
            val lines = f.readLines().filter { it.isNotEmpty() }
            assertEquals(1, lines.size)
            assertTrue(lines[0], lines[0].contains(";uncaught;"))
            RecorderStartupLog.markStarted()
            handler.uncaughtException(Thread.currentThread(), IllegalStateException("b"))
            assertEquals("after start nothing is written", 1, f.readLines().count { it.isNotEmpty() })
            assertEquals("the previous handler ran both times", 2, seen.get())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(saved)
        }
    }

    @Test
    fun `the watermark skips what was said, finds a line by epoch and pid, and says all when the ring rotated past it`() {
        val a = lineFor(1, 10); val b = lineFor(2, 11); val c = lineFor(3, 12)
        val text = "$a\n$b\n$c\n"
        assertTrue("mark at the newest: nothing", decide(text, Mark(3, 12)).first.lines.isEmpty())
        val mid = decide(text, Mark(2, 11)).first
        assertEquals(1, mid.lines.size)
        assertTrue(mid.lines[0].render().endsWith("older=0"))
        assertEquals(Mark(3, 12), mid.mark)
        val rotated = decide(text, Mark(99, 1)).first
        assertTrue("an unknown mark says the newest and counts the older", rotated.lines[0].render().endsWith("older=2"))
        assertTrue("same epoch, other pid is not the mark", decide(text, Mark(2, 99)).first.lines[0].render().endsWith("older=2"))
    }

    @Test
    fun `a full ring drops the oldest whole lines first and keeps the newest`() {
        val f = tmp.newFile("bound")
        val pad = "y".repeat(3_000)
        for (n in 1..9) RecorderStartupLog.append(f, "v1;$n;boot;1;main;c;frames=1;ours=;first=$pad") { }
        val text = f.readText()
        assertTrue(text.length <= RecorderStartupLog.MAX_BYTES)
        assertTrue(text.endsWith("\n"))
        val lines = text.lines().filter { it.isNotEmpty() }
        assertTrue("whole lines only", lines.all { it.startsWith("v1;") && it.endsWith(pad) })
        val epochs = lines.map { it.split(';')[1].toInt() }
        assertEquals("the newest line is kept", 9, epochs.last())
        assertEquals("what is kept is the newest run of lines, in order", (epochs.first()..9).toList(), epochs)
        assertTrue("the oldest were dropped", epochs.first() > 1)
    }

    @Test
    fun `a new line longer than the whole ring is still kept whole`() {
        val f = tmp.newFile("long")
        val long = "v1;9;boot;1;main;c;frames=1;ours=;first=" + "y".repeat(5_000)
        repeat(6) { RecorderStartupLog.append(f, long) { } }
        val text = f.readText()
        assertTrue(text.length <= RecorderStartupLog.MAX_BYTES)
        assertTrue("whole lines only", text.lines().filter { it.isNotEmpty() }.all { it == long })
    }

    // ---- G06-D r2 M4 ----

    @Test
    fun `an exit that is not an exception writes its own stage record, and the app tells it`() {
        val f = tmp.newFile("stage-only")
        assertEquals(RecorderStartupLog.Write.WRITTEN, RecorderStartupLog.recordStage(Stage.SECRET, 1, 2, f))
        assertEquals(RecorderStartupLog.Write.WRITTEN, RecorderStartupLog.recordStage(Stage.ARGS, 1, 2, f))
        val parsed = RecorderStartupLog.parse(f.readText())
        assertEquals(listOf(Stage.SECRET, Stage.ARGS), parsed.map { (it as Parsed.Good).record.stage })
        val said = decide(f.readText()).first.lines.single().render()
        assertTrue(said, said.contains("stage=ARGS"))
        assertTrue("no exception class: the closed word for none", said.contains("class=NONE"))
    }

    @Test
    fun `a stage-only record is silent once the recorder started, like any other`() {
        val f = tmp.newFile("stage-started")
        RecorderStartupLog.markStarted()
        assertEquals(RecorderStartupLog.Write.SKIPPED, RecorderStartupLog.recordStage(Stage.SECRET, 1, 2, f))
        assertEquals(0L, f.length())
    }

    @Test
    fun `an unwritable ring is answered unwritable by a stage-only record too`() {
        val dir = tmp.newFolder("stage-dir")
        assertEquals(RecorderStartupLog.Write.UNWRITABLE, RecorderStartupLog.recordStage(Stage.ARGS, 1, 2, dir))
    }
}
