package com.baba.callvault.services.recording.handoff

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #432 round 2, B1-3: the native drain reports the tail it had to drop when its final flush was abandoned. */
class DrainStatsTest {

    @Test
    fun `the abandoned flush and its unwritten bytes come back, and say how long a tail was lost`() {
        val b = ByteBuffer.allocateDirect(AudioHandoffNative.STATS_BYTES).order(ByteOrder.nativeOrder())
        val l = b.asLongBuffer()
        l.put(0, 1000); l.put(1, 0); l.put(2, 0); l.put(3, 5000); l.put(4, 1); l.put(5, 48_000L * 4 * 3)
        val s = AudioHandoffNative.DrainStats.read(b)
        assertTrue(s.flushAbandoned)
        assertEquals(3_000L, s.droppedTailMs(sampleRate = 48_000, frameSize = 4))
    }

    @Test
    fun `the native stats buffer holds twelve values`() {
        // G02-D3: [6] is the BOOTTIME of the last frame the drain read (a K1 segment's end); the size grew from 48 to 56 bytes with it.
        assertEquals(96, AudioHandoffNative.STATS_BYTES)
        val src = listOf(java.io.File("src/main/cpp/audiohandoff.cpp"), java.io.File("app/src/main/cpp/audiohandoff.cpp")).first { it.isFile }.readText()
        assertTrue(src.contains("s[5] ="))
        assertTrue(src.contains("s[6] ="))
        assertTrue(src.contains("s[7] =") && src.contains("s[8] ="))
    }

    @Test
    fun `the last frame read comes back as a BOOTTIME, and an older native side without it reads as none`() {
        val b = ByteBuffer.allocateDirect(AudioHandoffNative.STATS_BYTES).order(ByteOrder.nativeOrder())
        b.asLongBuffer().put(6, 123_456_789L)
        assertEquals(123_456_789L, AudioHandoffNative.DrainStats.read(b).lastReadBoottimeNs)
        val old = ByteBuffer.allocateDirect(48).order(ByteOrder.nativeOrder())
        assertEquals(0L, AudioHandoffNative.DrainStats.read(old).lastReadBoottimeNs)
    }
}
