/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G07-E (#368): the keep-alive's per-tick work rides ONE owned worker. A snapshot and a USB read coalesce; a heartbeat mark never does. */
class KeepAliveIoTest {

    private val queue = ArrayDeque<Runnable>()
    private var open = true
    private val io = KeepAliveIo { work -> if (open) { queue.add(work); true } else false }

    private fun drain() { while (queue.isNotEmpty()) queue.poll().run() }

    @Test
    fun `three requests for the same snapshot before the worker runs are one run`() {
        var ran = 0
        repeat(3) { io.snapshot("tick/alive") { ran++ } }
        drain()
        assertEquals(1, ran)
    }

    @Test
    fun `a different snapshot word is its own run`() {
        val ran = mutableListOf<String>()
        io.snapshot("tick/alive") { ran += "tick" }
        io.snapshot("screen/alive") { ran += "screen" }
        drain()
        assertEquals(listOf("tick", "screen"), ran)
    }

    @Test
    fun `a request made while the run is under way is not lost`() {
        var ran = 0
        io.snapshot("k") { ran++; io.snapshot("k") { ran++ } }
        drain()
        assertEquals(2, ran)
    }

    @Test
    fun `the USB read coalesces apart from snapshots`() {
        var reads = 0
        var snaps = 0
        repeat(2) { io.usbRead("a") { reads++ }; io.snapshot("k") { snaps++ } }
        drain()
        assertEquals(1, reads)
        assertEquals(1, snaps)
    }

    @Test
    fun `a tick's USB read does not absorb an event's read`() {
        val ran = mutableListOf<String>()
        io.usbRead("tick") { ran += "tick" }
        io.usbRead("event") { ran += "event" }
        drain()
        assertEquals(listOf("tick", "event"), ran)
    }

    @Test
    fun `a latest-wins mark waiting behind a stalled run is one run, not one per tick`() {
        var marks = 0
        repeat(5) { io.latest("mark") { marks++ } }
        drain()
        assertEquals(1, marks)
    }

    @Test
    fun `a mark on its own worker is delivered while another worker's run is blocked`() {
        val slow = Executors.newSingleThreadExecutor()
        val fast = Executors.newSingleThreadExecutor()
        try {
            val release = CountDownLatch(1)
            val started = CountDownLatch(1)
            val ioSlow = KeepAliveIo { slow.execute(it); true }
            val ioMark = KeepAliveIo { fast.execute(it); true }
            ioSlow.usbRead("tick") { started.countDown(); release.await() }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val delivered = CountDownLatch(1)
            ioMark.latest("mark") { delivered.countDown() }
            assertTrue("the mark waited behind the blocked read", delivered.await(5, TimeUnit.SECONDS))
            release.countDown()
        } finally {
            slow.shutdownNow(); fast.shutdownNow()
        }
    }

    @Test
    fun `a failing run does not stop the worker or leave its key held`() {
        var ran = 0
        io.snapshot("k") { error("boom") }
        io.snapshot("other") { ran++ }
        drain()
        io.snapshot("k") { ran++ }
        drain()
        assertEquals(2, ran)
    }

    @Test
    fun `a stopped worker takes nothing and a later request still posts once it is back`() {
        open = false
        assertFalse(io.snapshot("k") { })
        open = true
        var ran = false
        assertTrue(io.snapshot("k") { ran = true })
        drain()
        assertTrue(ran)
    }
}
