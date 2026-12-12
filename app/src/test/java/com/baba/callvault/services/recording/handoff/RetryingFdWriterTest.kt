/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Review C117 (fix round): the native drain sets O_NONBLOCK on the recording's write end, and the channel relay's duplicate shares
 * that flag. A write that would block (EAGAIN) because the encoder lags is a wait, not an error.
 */
class RetryingFdWriterTest {

    @Test
    fun `a write that would block is retried until the pipe has room, and every byte arrives in order`() {
        val sink = ByteArrayOutputStream()
        var blockedLeft = 5
        var waits = 0
        val writer = RetryingFdWriter(
            writeOnce = { b, o, l ->
                if (blockedLeft > 0) { blockedLeft--; -1 } else { val n = minOf(l, 3); sink.write(b, o, n); n } // partial writes too
            },
            awaitWritable = { waits++; true },
            closeFd = {},
        )

        writer.write(ByteArray(10) { it.toByte() }, 0, 10)

        assertArrayEquals(ByteArray(10) { it.toByte() }, sink.toByteArray())
        assertEquals(5, waits)
    }

    @Test
    fun `a write that stays blocked for too long gives up with an error instead of waiting forever`() {
        val writer = RetryingFdWriter({ _, _, _ -> -1 }, { true }, {}, maxBlockedSlices = 4)
        try {
            writer.write(ByteArray(2), 0, 2)
            fail("expected a timeout")
        } catch (e: IOException) {
            assertTrue(e.message, "blocked" in e.message.orEmpty())
        }
    }

    @Test
    fun `a cancel ends a waiting write at once`() {
        var slices = 0
        lateinit var writer: RetryingFdWriter
        writer = RetryingFdWriter({ _, _, _ -> -1 }, { slices++; if (slices == 2) writer.cancel(); true }, {}, maxBlockedSlices = 1_000)
        try {
            writer.write(ByteArray(2), 0, 2)
            fail("expected a cancel")
        } catch (e: IOException) {
            assertTrue(slices < 10)
        }
    }

    @Test
    fun `a real error is not retried`() {
        val writer = RetryingFdWriter({ _, _, _ -> throw IOException("EPIPE") }, { true }, {})
        try { writer.write(ByteArray(1), 0, 1); fail() } catch (e: IOException) { assertEquals("EPIPE", e.message) }
    }

    @Test
    fun `close closes the descriptor once`() {
        var closed = 0
        val writer = RetryingFdWriter({ _, _, l -> l }, { true }, { closed++ })
        writer.close(); writer.close()
        assertEquals(1, closed)
    }

    @Test
    fun `the relay survives an encoder that lags (the pipe would block) and loses nothing`() {
        var blocked = 3
        val sink = ByteArrayOutputStream()
        val writer = RetryingFdWriter({ b, o, l -> if (blocked-- > 0) -1 else { sink.write(b, o, l); l } }, { true }, {})
        val relay = PcmChannelRelay(ByteArrayInputStream(ByteArray(8) { 1 }), writer, 1, 1)
        relay.start()
        assertTrue(relay.awaitDone(5_000))
        assertEquals(8, sink.size())
    }

    @Test
    fun `cancelling a relay that waits for input ends it`() {
        // like a pipe read on Android: blocks until data arrives or another thread closes it
        val gate = java.util.concurrent.CountDownLatch(1)
        val input = object : java.io.InputStream() {
            override fun read(): Int = throw IOException("unused")
            override fun read(b: ByteArray, off: Int, len: Int): Int { gate.await(); throw IOException("closed") }
            override fun close() { gate.countDown() }
        }
        val relay = PcmChannelRelay(input, ByteArrayOutputStream(), 1, 1)
        relay.start()
        assertFalse(relay.awaitDone(100))
        relay.cancel()
        assertTrue("a cancelled relay ends", relay.awaitDone(5_000))
    }
}
