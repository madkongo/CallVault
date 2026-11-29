/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.SwitchLog
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import com.baba.callvault.utils.safelog.templates.CallEndLines
import com.baba.callvault.utils.safelog.templates.WriterLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections

/** The probe paths of the tests: an enum of ours, as the batches will use (Arg.code prints the constant's name). */
enum class ProbePathSample { carrier }

/**
 * G12-B2 F0b (BabApps #484, design W3-G12B2 §3, §10): every always-on sink takes a SafeLine, through the REAL sink and file
 * (Robolectric filesDir, drained), and the line it writes is byte for byte the line the String form wrote. A SafeLine
 * posted from the main thread is built on `cv-always-on`, not on the caller's thread, and the crash flush builds what is
 * still queued.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SafeLineSinksTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val shared get() = File(app.filesDir, "usb_debugging_events.txt")
    private val decisions get() = File(app.filesDir, "call_decisions.txt")
    private val driveFiles get() = listOf(File(app.filesDir, "drive_copy_journal.txt"), File(app.filesDir, "drive_copy_journal_copier.txt"))

    @Before
    fun setUp() {
        AlwaysOnWriter.resetForTest()
        clean()
    }

    @After
    fun tearDown() {
        AlwaysOnWriter.resetForTest()
        clean()
    }

    private fun clean() {
        shared.delete()
        decisions.delete()
        driveFiles.forEach { it.delete() }
    }

    /** The always-on shared file's lines with the "yyyy-MM-dd HH:mm:ss.SSS@epoch " prefix taken off. */
    private fun bodies(file: File): List<String> {
        AlwaysOnWriter.drainForTest()
        return file.takeIf { it.exists() }?.readLines().orEmpty().map { it.replace(Regex("""^\S+ \S+@\d+ """), "") }
    }

    private val refused = SafeLine.of(WriterLines.VOCABULARY_INSTALL_REFUSED)
    private val refusedText = "framework vocabulary install refused: one is already installed"

    @Test
    fun `CallEndLog record with a SafeLine writes the line the String form wrote`() {
        CallEndLog.record(app, refusedText)
        CallEndLog.record(app, refused)
        val lines = bodies(shared)
        assertEquals(listOf("call: $refusedText", "call: $refusedText"), lines)
    }

    @Test
    fun `CallEndLog decision with a SafeLine reaches both files`() {
        CallEndLog.decision(app, refused)
        assertEquals(listOf("call: $refusedText"), bodies(shared))
        assertEquals(listOf(refusedText), bodies(decisions))
    }

    @Test
    fun `timedProbe with a SafeLine writes the two probe lines the String form wrote, and never the person's name`() {
        val name = "20260101_120000.000+0200_in_Dana Cohen.ogg"
        CallEndLog.timedProbe(app, Arg.code(ProbePathSample.carrier), name) { 5L }
        CallEndLog.timedProbe(app, Arg.code(ProbePathSample.carrier), name) { 5L }
        val lines = bodies(shared)
        assertEquals(4, lines.size)
        assertEquals(lines[0], lines[2])
        assertTrue(lines[0], lines[0].startsWith("call: end-of-call duration probe start (carrier): stamp=20260101120000000.ogg dir=in"))
        assertTrue(lines[3], Regex("""call: end-of-call duration probe end \(carrier\): stamp=\d{17}\.ogg dir=in elapsed=\d+ms result=5ms""").matches(lines[3]))
        assertEquals(lines[1].replace(Regex("""elapsed=\d+"""), ""), lines[3].replace(Regex("""elapsed=\d+"""), ""))
        assertFalse(lines.joinToString().contains("Dana") || lines.joinToString().contains("Cohen"))
    }

    @Test
    fun `UsbDebuggingEvents and TransportTimeline write their SafeLine as the String form wrote it`() {
        UsbDebuggingEvents.record(app, "a plain line", 1_700_000_000_000L)
        UsbDebuggingEvents.record(app, refused, 1_700_000_000_001L)
        TransportTimeline.event(app, refusedText)
        TransportTimeline.event(app, refused)
        assertEquals(listOf("a plain line", refusedText, "event: $refusedText", "event: $refusedText"), bodies(shared))
    }

    @Test
    fun `a SafeLine keeps the time of its event`() {
        UsbDebuggingEvents.record(app, refused, 1_700_000_000_123L)
        AlwaysOnWriter.drainForTest()
        assertTrue(shared.readText(), shared.readText().contains("@1700000000123 "))
    }

    @Test
    fun `a nested line is written inside its wrapper, as one entry`() {
        val line = SafeLine.of(CallEndLines.CALL_LINE, Arg.line(SafeLine.of(WriterLines.WRITER_DROPPED, Arg.count(3))))
        CallEndLog.record(app, line)
        assertEquals(listOf("call: call: (always-on writer: 3 lines dropped, queue full)"), bodies(shared))
        assertEquals(1, shared.readLines().size)
    }

    @Test
    fun `DriveCopyJournal and SwitchLog take a SafeLine`() {
        DriveCopyJournal.record(app, refusedText)
        DriveCopyJournal.record(app, refused)
        val drive = File(app.filesDir, "drive_copy_journal.txt").readLines().map { it.substring(24) }
        assertEquals(listOf(refusedText, refusedText), drive)
        DriveCopyJournal.record(app, refused, fromCopier = true)
        assertEquals("[:drive] $refusedText", File(app.filesDir, "drive_copy_journal_copier.txt").readLines().single().substring(24))
        // On the main looper SwitchLog writes from an IO thread: wait for the line to be posted.
        SwitchLog.line(app, refused)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (bodies(shared).isEmpty() && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals(listOf("event: $refusedText"), bodies(shared))
    }

    @Test
    fun `a SafeLine posted from the main thread is built on cv-always-on and equals the off-main text`() {
        assertTrue("Robolectric runs the test on the main looper", Looper.getMainLooper().isCurrentThread)
        val line = SafeLine.of(WriterLines.WRITER_DROPPED, Arg.count(7))
        val seen = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val sink = AlwaysOnWriter.Sink { _, text -> seen += Thread.currentThread().name to text }
        AlwaysOnWriter.holdForTest = true
        AlwaysOnWriter.post(1L, sink, line)
        assertFalse("the caller's thread built the line", line.isRendered)
        AlwaysOnWriter.holdForTest = false
        AlwaysOnWriter.post(2L, sink, SafeLine.of(WriterLines.WRITER_DROPPED, Arg.count(7)))
        val deadline = System.nanoTime() + 10_000_000_000L
        while (seen.size < 2 && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals(listOf(AlwaysOnWriter.THREAD_NAME, AlwaysOnWriter.THREAD_NAME), seen.map { it.first })
        assertEquals("(always-on writer: 7 lines dropped, queue full)", seen[0].second)
        assertTrue(line.isRendered)
        // Off the main thread the same line is written at once, with the same text.
        AlwaysOnWriter.isMainThread = { false }
        val offMain = Collections.synchronizedList(mutableListOf<String>())
        AlwaysOnWriter.submit(3L, { _, text -> offMain += text }, SafeLine.of(WriterLines.WRITER_DROPPED, Arg.count(7)))
        assertEquals(listOf(seen[0].second), offMain)
    }

    @Test
    fun `the crash flush builds a SafeLine that is still queued`() {
        val written = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val sink = AlwaysOnWriter.Sink { _, text -> written += Thread.currentThread().name to text }
        AlwaysOnWriter.holdForTest = true
        val line = SafeLine.of(WriterLines.WRITER_DROPPED, Arg.count(2))
        AlwaysOnWriter.post(1L, sink, line)
        assertTrue(written.isEmpty())
        assertTrue(AlwaysOnWriter.flushSync())
        assertEquals(listOf("(always-on writer: 2 lines dropped, queue full)"), written.map { it.second })
        assertTrue("the flush runs on the calling thread", written.single().first != AlwaysOnWriter.THREAD_NAME)
    }

    @Test
    fun `the writer's own lines are templates that read as before`() {
        assertEquals("always-on writer restarted (1 since start, cause Foo)", SafeLine.of(WriterLines.WRITER_RESTARTED, Arg.count(1), Arg.cls(Foo::class)).render())
        assertEquals("always-on writer restarted (2 since start, cause unknown)", SafeLine.of(WriterLines.WRITER_RESTARTED_UNKNOWN, Arg.count(2)).render())
        assertEquals("(always-on writer: 5 lines dropped, queue full)", SafeLine.of(WriterLines.WRITER_DROPPED, Arg.count(5)).render())
        // Through the real queue: a lane that overflows says so with the template.
        val lane = AlwaysOnWriter.lane("drop-test", 1)
        val written = Collections.synchronizedList(mutableListOf<String>())
        AlwaysOnWriter.holdForTest = true
        repeat(3) { AlwaysOnWriter.post(10L + it, { _, text -> written += text }, SafeLine.of(WriterLines.VOCABULARY_INSTALL_REFUSED), lane) }
        AlwaysOnWriter.holdForTest = false
        AlwaysOnWriter.drainForTest()
        assertEquals(listOf(refusedText, "(always-on writer: 2 lines dropped, queue full)"), written)
    }

    @Test
    fun `a recording name through Arg recording keeps no person in the file`() {
        val probe = SafeLine.of(CallEndLines.PROBE_START, Arg.code(ProbePathSample.carrier), Arg.recording("20260101_120000.000+0200_voip-DanaBank_a.Levi.ogg"))
        CallEndLog.record(app, probe)
        val text = bodies(shared).joinToString("\n")
        assertTrue(text, text.contains("stamp="))
        listOf("Dana", "Bank", "Levi").forEach { assertFalse(it + " in " + text, text.contains(it)) }
    }

    // ---- rendering stays off the caller's thread (general review L1, F0b r2) ----

    private fun dropped(n: Int) = SafeLine.of(WriterLines.WRITER_DROPPED, Arg.count(n))

    private fun logcat(tag: String) = org.robolectric.shadows.ShadowLog.getLogs().filter { it.tag == tag }.map { it.msg }

    @Test
    fun `a nested line is built when it is read, not when it is wrapped`() {
        val inner = dropped(9)
        val arg = Arg.line(inner)
        assertFalse("Arg.line built the nested line on the caller's thread", inner.isRendered)
        assertEquals("(always-on writer: 9 lines dropped, queue full)", arg.render())
        assertTrue(inner.isRendered)
    }

    @Test
    fun `CallEndLog record and decision from the main thread build nothing on the main thread`() {
        assertTrue("Robolectric runs the test on the main looper", Looper.getMainLooper().isCurrentThread)
        org.robolectric.shadows.ShadowLog.clear()
        val a = dropped(4)
        val b = dropped(5)
        AlwaysOnWriter.holdForTest = true
        CallEndLog.record(app, a)
        CallEndLog.decision(app, b)
        assertFalse("record built its line on the main thread", a.isRendered)
        assertFalse("decision built its line on the main thread", b.isRendered)
        AlwaysOnWriter.holdForTest = false
        assertEquals(listOf("call: (always-on writer: 4 lines dropped, queue full)", "call: (always-on writer: 5 lines dropped, queue full)"), bodies(shared))
        assertEquals(listOf("(always-on writer: 5 lines dropped, queue full)"), bodies(decisions))
        // The ordinary log keeps its copy of the line, written by the same writer.
        assertEquals(listOf("(always-on writer: 4 lines dropped, queue full)", "(always-on writer: 5 lines dropped, queue full)"), logcat(CallEndLog.TAG))
    }

    @Test
    fun `TransportTimeline event and SwitchLog line from the main thread build nothing on the main thread`() {
        org.robolectric.shadows.ShadowLog.clear()
        val a = dropped(6)
        val b = dropped(8)
        AlwaysOnWriter.holdForTest = true
        TransportTimeline.event(app, a)
        SwitchLog.line(app, b)
        assertFalse("TransportTimeline.event built its line on the main thread", a.isRendered)
        assertFalse("SwitchLog.line built its line on the main thread", b.isRendered)
        AlwaysOnWriter.holdForTest = false
        assertEquals(listOf("event: (always-on writer: 6 lines dropped, queue full)", "event: (always-on writer: 8 lines dropped, queue full)"), bodies(shared))
        assertEquals(listOf("(always-on writer: 8 lines dropped, queue full)"), logcat("CV:ModeSwitch"))
    }

    @Test
    fun `UsbDebuggingEvents and CallDecisionJournal keep building on the writer`() {
        val a = dropped(1)
        val b = dropped(2)
        AlwaysOnWriter.holdForTest = true
        UsbDebuggingEvents.record(app, a, 5L)
        CallDecisionJournal.record(app, b, 6L)
        assertFalse(a.isRendered)
        assertFalse(b.isRendered)
        AlwaysOnWriter.holdForTest = false
        assertEquals(1, bodies(shared).size)
        assertEquals(1, bodies(decisions).size)
    }

    @Test
    fun `DriveCopyJournal renders at once because it writes at once`() {
        // The one sink that builds on the caller's thread, by design: it has no writer queue. It appends under its own lock on the
        // thread that calls (the :drive copier's, or an IO thread), so building the text there adds nothing to a wait.
        val line = dropped(3)
        DriveCopyJournal.record(app, line)
        assertTrue(line.isRendered)
        assertEquals(1, File(app.filesDir, "drive_copy_journal.txt").readLines().size)
    }

    private class Foo
}
