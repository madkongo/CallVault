/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections

/**
 * G12-A1 (design §2.1, §9): the writer keeps the posting order and the caller's event time, drops and counts past 512 queued
 * lines, and writes an off-main line at once on the caller's thread. Plain JVM: the main-thread check is injected.
 */
class AlwaysOnWriterTest {

    private data class Written(val atMs: Long, val line: String, val thread: String)

    private val written: MutableList<Written> = Collections.synchronizedList(mutableListOf())
    private val sink = AlwaysOnWriter.Sink { at, line -> written += Written(at, line, Thread.currentThread().name) }

    @Before
    fun setUp() {
        AlwaysOnWriter.resetForTest()
        written.clear()
    }

    @After
    fun tearDown() = AlwaysOnWriter.resetForTest()

    @Test
    fun `main-thread lines keep their order and the caller's time`() {
        AlwaysOnWriter.isMainThread = { true }
        (1..50).forEach { AlwaysOnWriter.submit(1_000L + it, sink, "line $it") }
        AlwaysOnWriter.flush()
        assertEquals((1..50).map { "line $it" }, written.map { it.line })
        assertEquals((1..50).map { 1_000L + it }, written.map { it.atMs })
    }

    @Test
    fun `600 posts drop 88 - one marker after the kept lines, at the first drop's time`() {
        AlwaysOnWriter.holdForTest = true
        repeat(600) { AlwaysOnWriter.post(it.toLong(), sink, "flood $it") }
        AlwaysOnWriter.flush()
        val lines = written.map { it.line }
        assertEquals(AlwaysOnWriter.LINE_QUEUE_MAX, lines.count { it.startsWith("flood ") })
        val markers = written.filter { it.line.contains("dropped") }
        assertEquals(listOf("(always-on writer: 88 lines dropped, queue full)"), markers.map { it.line })
        assertEquals("right after the last line queued before the drop", "flood 511", lines[lines.indexOf(markers.single().line) - 1])
        assertEquals("stamped with the first dropped line's time", 512L, markers.single().atMs)
        assertEquals("the oldest are kept, the newest dropped", "flood 0", lines[0])
    }

    @Test
    fun `each lane drops on its own and marks its own sink`() {
        AlwaysOnWriter.holdForTest = true
        val a = AlwaysOnWriter.lane("a.txt", 2)
        val b = AlwaysOnWriter.lane("b.txt", 3)
        val inA = Collections.synchronizedList(mutableListOf<Pair<Long, String>>())
        val inB = Collections.synchronizedList(mutableListOf<Pair<Long, String>>())
        (1..5).forEach { AlwaysOnWriter.post(it.toLong(), { at, l -> inA += at to l }, "a$it", a) }
        (1..4).forEach { AlwaysOnWriter.post(10L + it, { at, l -> inB += at to l }, "b$it", b) }
        AlwaysOnWriter.flush()
        assertEquals(listOf(1L to "a1", 2L to "a2", 3L to "(always-on writer: 3 lines dropped, queue full)"), inA.toList())
        assertEquals(listOf(11L to "b1", 12L to "b2", 13L to "b3", 14L to "(always-on writer: 1 lines dropped, queue full)"), inB.toList())
    }

    @Test
    fun `an off-main line is written at once, on the caller's thread`() {
        AlwaysOnWriter.isMainThread = { false }
        AlwaysOnWriter.submit(7L, sink, "now")
        assertEquals(listOf(Written(7L, "now", Thread.currentThread().name)), written.toList())
    }

    @Test
    fun `a posted line is written on cv-always-on`() {
        AlwaysOnWriter.isMainThread = { true }
        AlwaysOnWriter.submit(1L, sink, "posted")
        val deadline = System.nanoTime() + 10_000_000_000L
        while (written.isEmpty() && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals(AlwaysOnWriter.THREAD_NAME, written.single().thread)
    }

    @Test
    fun `the header names the restarts, both queues and the oldest state write`() {
        AlwaysOnWriter.holdForTest = true
        AlwaysOnWriter.post(1L, sink, "x")
        AlwaysOnWriter.postState { }
        val header = AlwaysOnWriter.headerLine()
        assertTrue(header, header.startsWith("Always-on writer: restarts="))
        assertTrue(header, header.contains("lineQueue=1 stateQueue=1 oldestStateAgeMs="))
        assertTrue(header, !header.contains("oldestStateAgeMs=none"))
    }
}
