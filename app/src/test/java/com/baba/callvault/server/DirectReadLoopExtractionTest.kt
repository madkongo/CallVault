/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #569/#571, commit 1: the read loop moved out of the session behind [CapturePort] with no change in what it does.
 * A scripted healthy read sequence must reach the queue exactly as the loop did before the move: one chunk per good read,
 * the bytes as read, nothing else, and the encoder told when the reader is done.
 */
class DirectReadLoopExtractionTest {

    private class Port(private val results: List<Int>, private val onEnd: () -> Unit, private val throwAtEnd: Boolean = false) : CapturePort {
        var next = 0
        override fun read(buf: ByteArray, len: Int): Int {
            if (next >= results.size) {
                onEnd()
                if (throwAtEnd) throw IllegalStateException("scripted read failure")
                return 0
            }
            val r = results[next++]
            if (r > 0) java.util.Arrays.fill(buf, 0, r, (next % 100 + 1).toByte())
            return r
        }
        override val bufferSizeInFrames: Int = 3_840
        override fun timestamp(): Pair<Long, Long>? = null
        override fun onRoutingChanged(listener: () -> Unit): (() -> Unit)? = null
        override val isRecording: Boolean = true
        override fun stopAndRelease(): Throwable? = null
    }

    private class Rig(results: List<Int>, throwAtEnd: Boolean = false) {
        @Volatile var stop = false
        val port = Port(results, { stop = true }, throwAtEnd)
        val queue = CaptureChunkQueue(4096, 240)
        val slot = RecordSlot<Held> { }
        var readerFinished = false
        var faultLine: String? = null
        var diagnostics: String? = null
        val host = object : ReadLoopHost {
            override fun readFaults(line: String) { faultLine = line }
            override fun finishComposite() {}
            override fun readerFinished() { readerFinished = true }
            override fun diagnostics(line: String) { diagnostics = line }
        }
        val noOpener = object : CaptureOpener {
            override fun open(firstChannels: Int): OpenedDirect? = null
            override fun start(port: CapturePort) {}
        }
        val time = object : ReaderTime {
            override fun nowMs(): Long = 0L
            override fun park(ms: Long): Boolean = stop
        }

        /** A watch nobody asks: a healthy sequence never reaches a decision. */
        val noWatch = object : ModeWatch {
            override fun demand(on: Boolean) {}
            override fun ask(kind: AskKind, notBeforeMs: Long, nowMs: Long, askedSinceMs: Long): ModeAnswer = ModeAnswer.Unreadable("closed")
            override val callEndedAtMs: Long? get() = null
        }

        init { slot.install(Held(port, 0, 2)) { true } }

        fun loop() = DirectReadLoop(slot, queue, null, host, noOpener, noWatch, time, stopped = { stop }, recoveryLog = CaptureRecoveryLog { "test" })
    }

    @Test
    fun `a healthy read sequence reaches the queue chunk for chunk and the encoder is told when the reader is done`() {
        val rig = Rig(List(50) { 4096 })

        rig.loop().run()

        val taken = ArrayList<Pair<Int, Byte>>()
        while (true) { val c = rig.queue.take(0) ?: break; taken += c.length to c.bytes[0]; rig.queue.recycle(c) }
        assertEquals(50, taken.size)
        assertTrue(taken.all { it.first == 4096 })
        assertEquals(List(50) { ((it + 1) % 100 + 1).toByte() }, taken.map { it.second })
        assertTrue(rig.readerFinished)
        assertEquals(0L, rig.queue.droppedChunks)
        assertNull("a clean call says nothing about read faults", rig.faultLine)
        assertEquals("fifty chunks queued before any take: only the backlog is reported", "peakBacklog=50", rig.diagnostics)
    }

    @Test
    fun `a read that throws still tells the encoder nothing more is coming and closes the queue`() {
        val rig = Rig(List(3) { 4096 }, throwAtEnd = true)

        val failure = runCatching { rig.loop().run() }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertTrue(rig.readerFinished)
        var chunks = 0
        while (true) { val c = rig.queue.take(0) ?: break; chunks++; rig.queue.recycle(c) }
        assertEquals(3, chunks)
        assertEquals(false, rig.queue.offer(ByteArray(4), 4))
    }

    @Test
    fun `chunk bytes come out exactly as read`() {
        val rig = Rig(listOf(4096, 2048))

        rig.loop().run()

        val a = rig.queue.take(0)!!
        assertEquals(4096, a.length)
        assertArrayEquals(ByteArray(4096) { 2 }, a.bytes.copyOf(4096))
        val b = rig.queue.take(0)!!
        assertEquals(2048, b.length)
    }
}
