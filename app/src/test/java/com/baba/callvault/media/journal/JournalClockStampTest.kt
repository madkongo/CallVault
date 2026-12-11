package com.baba.callvault.media.journal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream

/** §2b clock stamps: one before the first sample and before the first write after each ≥ 1 s gap; never otherwise. */
class JournalClockStampTest {

    @Test
    fun `stamps come before the first sample and after each second, and bound every write`() {
        var now = 1_000L
        val out = ByteArrayOutputStream()
        out.write(AacJournal.preamble(1, 0))
        val sink = StreamJournalSink(out, { now }) {}
        sink.format(48_000, 2, byteArrayOf(0x11, 0x90.toByte()), 21_333)
        val writeTimes = ArrayList<Long>()
        repeat(200) {
            sink.beforeSample()
            writeTimes += now // the muxer write happens here
            sink.afterSample(200, it * 21_333L)
            now += 21L
        }
        val bytes = out.toByteArray()
        val stamps = stampsIn(bytes)
        // 200 samples from 1000 to 5179 ms: a stamp at 1000, 2008, 3016, 4024, 5032 ms (the first write at or after each second).
        assertEquals(listOf(1_000L, 2_008L, 3_016L, 4_024L, 5_032L), stamps)
        val r = AacJournal.read(bytes, 200L * 200)
        assertEquals(200, r.count)
        writeTimes.forEach { t -> assertTrue("write at $t after ${r.lastStampMs}+1000", t < r.lastStampMs!! + 1_000L) }
    }

    @Test
    fun `no stamp and no records before the format block`() {
        val out = ByteArrayOutputStream()
        val sink = StreamJournalSink(out, { 5L }) {}
        sink.beforeSample()
        sink.afterSample(10, 0)
        assertEquals(0, out.size())
    }

    @Test
    fun `a throwing stream breaks the journal once, says so once, and never throws`() {
        val lines = mutableListOf<String>()
        var calls = 0
        val failing = object : OutputStream() {
            override fun write(b: Int) = throw java.io.IOException("disk")
            override fun write(b: ByteArray, off: Int, len: Int) { calls++; if (calls > 1) throw java.io.IOException("disk") }
        }
        val sink = StreamJournalSink(failing, { 0L }) { lines += it.render() }
        sink.format(48_000, 1, byteArrayOf(1, 2), 21_333)
        repeat(50) { sink.beforeSample(); sink.afterSample(100, 0) }
        assertTrue(sink.broken)
        assertEquals(1, lines.size)
        assertTrue(lines[0], lines[0].startsWith("journal: broken reason="))
        assertEquals(2, calls)
    }

    @Test
    fun `a slow write drops the journal after that one write`() {
        var now = 0L
        val lines = mutableListOf<String>()
        var writes = 0
        val slow = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) { writes++; if (writes == 3) now += 500L }
        }
        val sink = StreamJournalSink(slow, { now }) { lines += it.render() }
        sink.format(48_000, 1, byteArrayOf(1, 2), 21_333)
        repeat(20) { sink.beforeSample(); sink.afterSample(100, it * 21_333L) }
        assertTrue(sink.broken)
        assertEquals(3, writes)
        assertTrue(lines.single().contains("_slow"))
    }

    private fun stampsIn(bytes: ByteArray): List<Long> {
        val bb = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.position(AacJournal.PREAMBLE_BYTES)
        bb.int; bb.get(); val csd = bb.get().toInt(); bb.position(bb.position() + csd); bb.int
        val out = ArrayList<Long>()
        while (bb.remaining() >= 2) {
            when (bb.short.toInt() and 0xFFFF) {
                0xFFFF -> out += bb.long
                0xFFFE -> bb.long
                else -> Unit
            }
        }
        return out
    }
}
