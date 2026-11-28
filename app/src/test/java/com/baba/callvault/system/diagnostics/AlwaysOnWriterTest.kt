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
    fun `600 posts drop 88 and say so before the next written line`() {
        AlwaysOnWriter.holdForTest = true
        repeat(600) { AlwaysOnWriter.post(it.toLong(), sink, "flood $it") }
        AlwaysOnWriter.flush()
        val lines = written.map { it.line }
        assertEquals(AlwaysOnWriter.LINE_QUEUE_MAX, lines.count { it.startsWith("flood ") })
        assertEquals(listOf("(always-on writer: 88 lines dropped, queue full)"), lines.filter { it.contains("dropped") })
        assertEquals("the count comes before the next line written", 0, lines.indexOfFirst { it.contains("dropped") })
        assertEquals("the oldest are kept, the newest dropped", "flood 0", lines[1])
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
