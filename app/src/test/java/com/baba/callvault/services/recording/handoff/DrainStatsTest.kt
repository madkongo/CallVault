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
    fun `the native stats buffer holds six values`() {
        assertEquals(48, AudioHandoffNative.STATS_BYTES)
        val src = listOf(java.io.File("src/main/cpp/audiohandoff.cpp"), java.io.File("app/src/main/cpp/audiohandoff.cpp")).first { it.isFile }.readText()
        assertTrue(src.contains("s[5] ="))
    }
}
