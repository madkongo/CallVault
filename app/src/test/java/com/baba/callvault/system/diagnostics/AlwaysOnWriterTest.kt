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
        (1..50).forEach { AlwaysOnWriter.submit(1_000L + it, sink, marker(it)) }
        AlwaysOnWriter.flush()
        assertEquals((1..50).map { "$it" }, written.map { it.line })
        assertEquals((1..50).map { 1_000L + it }, written.map { it.atMs })
    }

    @Test
    fun `600 posts drop 88 - one marker after the kept lines, at the first drop's time`() {
        // A drain task another test left on its way (past the hold check, or waiting on the drain lock) would write one queued
        // line into this sink and free a slot: 513 kept. Hold first, then wait it out.
        AlwaysOnWriter.holdForTest = true
        AlwaysOnWriter.awaitIdleForTest()
        repeat(600) { AlwaysOnWriter.post(it.toLong(), sink, marker(it)) }
        AlwaysOnWriter.flush()
        val lines = written.map { it.line }
        assertEquals(AlwaysOnWriter.LINE_QUEUE_MAX, lines.count { it.matches(Regex("""\d+""")) })
        val markers = written.filter { it.line.contains("dropped") }
        assertEquals(listOf("(always-on writer: 88 lines dropped, queue full)"), markers.map { it.line })
        assertEquals("right after the last line queued before the drop", "511", lines[lines.indexOf(markers.single().line) - 1])
        assertEquals("stamped with the first dropped line's time", 512L, markers.single().atMs)
        assertEquals("the oldest are kept, the newest dropped", "0", lines[0])
    }

    @Test
    fun `each lane drops on its own and marks its own sink`() {
        AlwaysOnWriter.holdForTest = true
        val a = AlwaysOnWriter.lane("a.txt", 2)
        val b = AlwaysOnWriter.lane("b.txt", 3)
        val inA = Collections.synchronizedList(mutableListOf<Pair<Long, String>>())
        val inB = Collections.synchronizedList(mutableListOf<Pair<Long, String>>())
        (1..5).forEach { AlwaysOnWriter.post(it.toLong(), { at, l -> inA += at to l }, marker(100 + it), a) }
        (1..4).forEach { AlwaysOnWriter.post(10L + it, { at, l -> inB += at to l }, marker(200 + it), b) }
        AlwaysOnWriter.flush()
        assertEquals(listOf(1L to "101", 2L to "102", 3L to "(always-on writer: 3 lines dropped, queue full)"), inA.toList())
        assertEquals(listOf(11L to "201", 12L to "202", 13L to "203", 14L to "(always-on writer: 1 lines dropped, queue full)"), inB.toList())
    }

    @Test
    fun `a line handed back keeps its place, so the drop marker still follows it (147)`() {
        AlwaysOnWriter.holdForTest = true
        val lane = AlwaysOnWriter.lane("handback.txt", 2)
        val out = Collections.synchronizedList(mutableListOf<String>())
        var handedBack = false
        val sinkTwo = AlwaysOnWriter.Sink { at, l ->
            if (!handedBack) {
                handedBack = true
                AlwaysOnWriter.repost(at, { a2, l2 -> out += l2 }, l, lane)
            } else {
                out += l
            }
        }
        AlwaysOnWriter.post(1L, { _, l -> out += l }, marker(1), lane)
        AlwaysOnWriter.post(2L, sinkTwo, marker(2), lane)
        AlwaysOnWriter.post(3L, { _, l -> out += l }, marker(3), lane) // dropped: the lane holds 2
        AlwaysOnWriter.flush()
        assertEquals(listOf("1", "2", "(always-on writer: 1 lines dropped, queue full)"), out.toList())
    }

    @Test
    fun `a bounded flush writes the decisions lane before the shared lane (148)`() {
        AlwaysOnWriter.holdForTest = true
        val order = Collections.synchronizedList(mutableListOf<String>())
        val shared = AlwaysOnWriter.lane("shared148.txt", AlwaysOnWriter.LINE_QUEUE_MAX)
        val decisions = AlwaysOnWriter.lane("decisions148.txt", AlwaysOnWriter.JOURNAL_QUEUE_MAX)
        AlwaysOnWriter.post(1L, { _, l -> order += "shared$l" }, marker(1), shared)
        AlwaysOnWriter.post(2L, { _, l -> order += "decision$l" }, marker(2), decisions)
        AlwaysOnWriter.flush()
        assertEquals(listOf("decision2", "shared1"), order.toList())
    }

    @Test
    fun `an off-main line is written at once, on the caller's thread`() {
        AlwaysOnWriter.isMainThread = { false }
        AlwaysOnWriter.submit(7L, sink, marker(55))
        assertEquals(listOf(Written(7L, "55", Thread.currentThread().name)), written.toList())
    }

    @Test
    fun `a posted line is written on cv-always-on`() {
        AlwaysOnWriter.isMainThread = { true }
        AlwaysOnWriter.submit(1L, sink, marker(1))
        val deadline = System.nanoTime() + 10_000_000_000L
        while (written.isEmpty() && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals(AlwaysOnWriter.THREAD_NAME, written.single().thread)
    }

    @Test
    fun `the header names the restarts, both queues and the oldest state write`() {
        AlwaysOnWriter.holdForTest = true
        AlwaysOnWriter.post(1L, sink, marker(1))
        AlwaysOnWriter.postState { }
        val header = AlwaysOnWriter.headerLine()
        assertTrue(header, header.startsWith("Always-on writer: restarts="))
        assertTrue(header, header.contains("lineQueue=1 stateQueue=1 oldestStateAgeMs="))
        assertTrue(header, !header.contains("oldestStateAgeMs=none"))
    }
}
