package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #432 §2e: the post-call decode of a scrcpy file is bounded, lossy, and a cut or failed decode is never silence. */
class ScrcpyLevelDecodeTest {

    private class Fake(
        private val chunks: Int,
        private val peak: Short,
        private val throwAt: Int = -1,
        private val clock: LongArray? = null,
        private val msPerChunk: Long = 0,
    ) : ScrcpyLevelDecode.PcmSource {
        override val channels = 2
        override val sampleRate = 48_000
        var i = 0
        var closed = false
        override fun next(): ByteArray? {
            if (i == throwAt) throw IllegalStateException("decoder died")
            if (i >= chunks) return null
            i++
            clock?.let { it[0] += msPerChunk }
            val b = ByteArray(4800 * 4) // 100 ms of stereo PCM-16
            for (k in 0 until 4800 * 2) { b[2 * k] = (peak.toInt() and 0xff).toByte(); b[2 * k + 1] = (peak.toInt() shr 8).toByte() }
            return b
        }
        override fun close() { closed = true }
    }

    @Test
    fun `a whole decode gives a lossy record with no exact-zero tail`() {
        val src = Fake(100, 3000)
        val out = ScrcpyLevelDecode.measure({ src })
        assertFalse(out.cut)
        assertTrue(out.levels!!.lossy)
        assertEquals(100, out.levels!!.track!!.windows)
        assertEquals(com.baba.callvault.server.CaptureLevels.NOT_MEASURED, out.levels!!.trailingZeroMs)
        assertTrue(src.closed)
    }

    @Test
    fun `a decode that runs past its bound is cut, and the cut record says so`() {
        val clock = longArrayOf(0L)
        val src = Fake(10_000, 3000, clock = clock, msPerChunk = 50)
        val out = ScrcpyLevelDecode.measure({ src }, boundMs = 1_000L, now = { clock[0] })
        assertTrue(out.cut)
        assertTrue(out.levels!!.track!!.truncated)
        assertTrue(src.closed)
    }

    @Test
    fun `a decoder that dies part-way gives a cut record, never silence`() {
        val out = ScrcpyLevelDecode.measure({ Fake(100, 0, throwAt = 40) })
        assertTrue(out.cut)
        assertTrue(out.levels!!.track!!.truncated)
    }

    @Test
    fun `a file that cannot be opened, or gives nothing, is not measured`() {
        assertNull(ScrcpyLevelDecode.measure({ throw java.io.IOException("no file") }).levels)
        assertNull(ScrcpyLevelDecode.measure({ Fake(0, 0) }).levels)
        assertNull(ScrcpyLevelDecode.measure({ Fake(10, 0, throwAt = 0) }).levels)
    }
}
