package com.baba.callvault.media.journal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

/** §2b / §3b.2: the journal's round trip, its escapes, and the rules for its end (L1, r2 N3, R3-4). */
class AacJournalTest {

    private val csd = byteArrayOf(0x11, 0x90.toByte())

    private class Clock(var ms: Long = 10_000L) { fun now() = ms }

    private fun journal(sizes: List<Int>, pts: List<Long>? = null, clock: Clock = Clock(), stepMs: Long = 21L, broken: MutableList<String> = mutableListOf()): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(AacJournal.preamble(bootCount = 7, createdElapsedMs = 9_000L))
        val sink = StreamJournalSink(out, clock::now) { broken += it.render() }
        sink.format(48_000, 1, csd, 21_333)
        sizes.forEachIndexed { i, s ->
            sink.beforeSample()
            sink.afterSample(s, pts?.get(i) ?: (i * 21_333L))
            clock.ms += stepMs
        }
        return out.toByteArray()
    }

    @Test
    fun `round trip - header, sizes and running pts`() {
        val j = journal(listOf(300, 310, 290))
        val r = AacJournal.read(j, payloadLength = 900)
        assertEquals(AacJournal.Header(7, 9_000L, 48_000, 1, csd, 21_333), r.header)
        assertArrayEquals(intArrayOf(300, 310, 290), r.sizes.copyOf(r.count))
        assertArrayEquals(longArrayOf(0, 21_333, 42_666), r.ptsUs.copyOf(r.count))
        assertEquals(0L, r.uncoveredBytes)
        assertEquals(0L, r.halfWrittenBytes)
    }

    @Test
    fun `a pts jump is carried by the escape`() {
        val j = journal(listOf(100, 100, 100), pts = listOf(0L, 21_333L, 5_000_000L))
        val r = AacJournal.read(j, 300)
        assertArrayEquals(longArrayOf(0, 21_333, 5_000_000), r.ptsUs.copyOf(r.count))
    }

    @Test
    fun `an incomplete record at EOF is ignored at every cut length`() {
        val full = journal(listOf(100, 100))
        // A torn u16 (1 byte of a size record).
        assertEquals(1, AacJournal.read(full.copyOf(full.size - 1), 200).count)
        // A stamp torn at each of its 10 bytes: written before a third sample.
        val clock = Clock()
        val withStamp = journal(listOf(100, 100), clock = clock, stepMs = 1_500L) // a stamp before every sample
        val stampAt = withStamp.size - 2 - 10 // the last sample's stamp
        for (cut in 1..9) {
            val r = AacJournal.read(withStamp.copyOf(stampAt + cut), 200)
            assertEquals("cut $cut", 1, r.count)
        }
    }

    @Test
    fun `a complete stamp as the very last record is valid and is the end bound`() {
        val clock = Clock(50_000L)
        val j = journal(listOf(100), clock = clock)
        val stampOnly = ByteArrayOutputStream().apply {
            write(j)
            write(java.nio.ByteBuffer.allocate(10).order(java.nio.ByteOrder.LITTLE_ENDIAN).putShort(0xFFFF.toShort()).putLong(61_000L).array())
        }.toByteArray()
        val r = AacJournal.read(stampOnly, 100)
        assertEquals(1, r.count)
        assertEquals(61_000L, r.lastStampMs)
    }

    @Test
    fun `cut mid-sample with the journal ahead - the half-written sample and later records are dropped, nothing uncovered`() {
        val j = journal(listOf(100, 100, 100, 100, 100))
        // The mdat holds 2 whole samples and 40 bytes of the third; records 4 and 5 were still in MPEG4Writer's memory.
        val r = AacJournal.read(j, 240)
        assertEquals(2, r.count)
        assertEquals(40L, r.halfWrittenBytes)
        assertEquals(0L, r.uncoveredBytes)
    }

    @Test
    fun `journal shorter than the mdat leaves the rest uncovered`() {
        val r = AacJournal.read(journal(listOf(100, 100)), 330)
        assertEquals(2, r.count)
        assertEquals(130L, r.uncoveredBytes)
    }

    @Test
    fun `a damaged preamble or format block gives no header and no records`() {
        val j = journal(listOf(100))
        val bad = j.copyOf().also { it[0] = 'X'.code.toByte() }
        assertNull(AacJournal.read(bad, 100).header)
        val preambleOnly = j.copyOf(AacJournal.PREAMBLE_BYTES + 3)
        val r = AacJournal.read(preambleOnly, 100)
        assertNull(r.header)
        assertNotNull(r.preambleBoot)
    }
}
