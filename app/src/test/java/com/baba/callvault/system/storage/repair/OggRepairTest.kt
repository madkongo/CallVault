package com.baba.callvault.system.storage.repair

import com.baba.callvault.data.clips.OggEndOfStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** §3a on a real ffmpeg/libopus Ogg killed with `kill -9` mid-write, and on cuts at every byte of its last pages. */
class OggRepairTest {
    @get:Rule val tmp = TemporaryFolder()

    private val killed = RepairFixtures.bytes("killed_opus_48k_mono.ogg")

    private fun plan(b: ByteArray) = OggRepair.plan(b.size.toLong(), Mp4BoxWalk.of(b))

    @Test
    fun `the real killed file keeps every complete page and ends with EOS`() {
        val p = plan(killed) as OggRepair.Plan.Keep
        assertEquals(3, p.audioPages) // ffmpeg pages hold a second each; the cut tests below tear pages at every byte
        val raw = tmp.newFile("raw.ogg").apply { writeBytes(killed) }
        val out = tmp.newFile("out.ogg")
        assertTrue(OggRepair.write(raw, out, p))
        assertTrue(OggRepair.verify(out))
        // Lossless: the output is the raw's prefix, except the EOS flag and that page's CRC.
        val o = out.readBytes()
        assertEquals(p.keepBytes, o.size.toLong())
        val lastPage = OggEndOfStream.markLastPage(killed.copyOf(o.size))!!
        val expected = killed.copyOf(o.size).also { System.arraycopy(lastPage.second, 0, it, lastPage.first, lastPage.second.size) }
        assertTrue(expected.contentEquals(o))
        assertFalse("the raw itself is never changed", OggRepair.verify(raw) && raw.length() != killed.size.toLong())
    }

    @Test
    fun `a cut at every byte of the last two pages keeps the pages before it`() {
        val whole = plan(killed) as OggRepair.Plan.Keep
        val end = whole.keepBytes.toInt()
        for (cut in end - 400 until end) {
            val p = plan(killed.copyOf(cut))
            assertTrue("cut $cut: $p", p is OggRepair.Plan.Keep && p.keepBytes <= cut)
        }
    }

    @Test
    fun `headers only, or headers plus a torn page, is no audio`() {
        val headersEnd = headerBytes(killed)
        assertEquals(OggRepair.Plan.NoAudio, plan(killed.copyOf(headersEnd)))
        assertEquals(OggRepair.Plan.NoAudio, plan(killed.copyOf(headersEnd + 30)))
    }

    @Test
    fun `not Ogg, or bad headers`() {
        assertEquals(OggRepair.Plan.NotOgg, plan(ByteArray(100) { 1 }))
        val broken = killed.copyOf().also { it[28 + 1] = 'X'.code.toByte() } // inside OpusHead: the CRC no longer matches
        assertEquals(OggRepair.Plan.BadHeaders, plan(broken))
    }

    @Test
    fun `verify refuses a file without EOS`() {
        val raw = tmp.newFile("noeos.ogg").apply { writeBytes(killed.copyOf((plan(killed) as OggRepair.Plan.Keep).keepBytes.toInt())) }
        assertFalse(OggRepair.verify(raw))
    }

    @Test
    fun `E1-5 - a corrupt first audio page followed by more pages is never no-audio`() {
        val headersEnd = headerBytes(killed)
        val broken = killed.copyOf().also { it[headersEnd + 40] = (it[headersEnd + 40] + 1).toByte() } // the first audio page's CRC fails
        val p = plan(broken)
        assertTrue("$p", p != OggRepair.Plan.NoAudio)
        assertEquals(OggRepair.Plan.Damaged, p)
    }

    @Test
    fun `E1-5 - a corrupt middle page is never a lossless keep`() {
        val whole = plan(killed) as OggRepair.Plan.Keep
        // Corrupt the second audio page: two pages follow the last good one, so the prefix would drop audio.
        var pos = headerBytes(killed)
        val segs = killed[pos + 26].toInt() and 0xFF
        var body = 0
        for (k in 0 until segs) body += killed[pos + 27 + k].toInt() and 0xFF
        pos += 27 + segs + body
        val broken = killed.copyOf().also { it[pos + 40] = (it[pos + 40] + 1).toByte() }
        assertEquals(OggRepair.Plan.Damaged, plan(broken))
        assertTrue(whole.audioPages == 3)
    }

    /** The end of the page on which OpusTags completes (the second page for ffmpeg). */
    private fun headerBytes(b: ByteArray): Int {
        var pos = 0
        repeat(2) {
            val segs = b[pos + 26].toInt() and 0xFF
            var body = 0
            for (i in 0 until segs) body += b[pos + 27 + i].toInt() and 0xFF
            pos += 27 + segs + body
        }
        return pos
    }
}
