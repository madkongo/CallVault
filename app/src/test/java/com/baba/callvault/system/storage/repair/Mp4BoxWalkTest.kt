package com.baba.callvault.system.storage.repair

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** §3b.1 on MPEG4Writer's real bytes (L2) and on a real killed ffmpeg file (mdat size 0). */
class Mp4BoxWalkTest {

    private val payload = RepairFixtures.aac("aac_48k_mono_ff.adts").payload

    private fun walk(b: ByteArray) = Mp4BoxWalk.walk(b.size.toLong(), Mp4BoxWalk.of(b))

    @Test
    fun `MPEG4Writer layout with the free reservation and the placeholder`() {
        val f = Mp4Fixtures.cutOff(payload)
        val r = walk(f) as Mp4BoxWalk.Result.CutOff
        assertEquals(Mp4Fixtures.headerBytes().toLong(), r.payloadStart)
        assertEquals(f.size.toLong(), r.payloadEnd)
        assertEquals(false, r.byScan)
    }

    @Test
    fun `a layout with no free box`() {
        val f = Mp4Fixtures.cutOff(payload, withFree = false)
        val r = walk(f) as Mp4BoxWalk.Result.CutOff
        assertEquals(Mp4Fixtures.headerBytes(withFree = false).toLong(), r.payloadStart)
    }

    @Test
    fun `a finished file has its moov`() {
        assertEquals(Mp4BoxWalk.Result.HasMoov, walk(Mp4Fixtures.finished(payload)))
    }

    @Test
    fun `truncations inside ftyp, free and the mdat header hold no audio, mid-sample is a cut-off`() {
        val f = Mp4Fixtures.cutOff(payload)
        val ftypEnd = Mp4Fixtures.FTYP.size
        val freeEnd = ftypEnd + Mp4Fixtures.free().size
        assertEquals(Mp4BoxWalk.Result.NotMp4, walk(f.copyOf(5)))
        assertEquals(Mp4BoxWalk.Result.NoPayload, walk(f.copyOf(ftypEnd - 3)))
        assertEquals(Mp4BoxWalk.Result.NoPayload, walk(f.copyOf(freeEnd - 100)))
        assertEquals(Mp4BoxWalk.Result.NoPayload, walk(f.copyOf(freeEnd + 12)))
        val mid = walk(f.copyOf(freeEnd + 16 + 500)) as Mp4BoxWalk.Result.CutOff
        assertEquals(500L, mid.payloadBytes)
    }

    @Test
    fun `a garbage box size falls back to the signature scan`() {
        val f = Mp4Fixtures.cutOff(payload)
        val ftypEnd = Mp4Fixtures.FTYP.size
        f[ftypEnd] = 0x7F // the free box's size now points far past the file
        f[ftypEnd + 4] = 'x'.code.toByte() // and its type is unknown
        val r = walk(f) as Mp4BoxWalk.Result.CutOff
        assertEquals(true, r.byScan)
        assertEquals(Mp4Fixtures.headerBytes().toLong(), r.payloadStart)
    }

    @Test
    fun `no mdat at all is BAD_CONTAINER`() {
        val f = Mp4Fixtures.FTYP + byteArrayOf(0, 0, 0, 16) + "junk".toByteArray() + ByteArray(8) + ByteArray(5000) { 7 }
        assertEquals(Mp4BoxWalk.Result.BadContainer, walk(f))
    }

    @Test
    fun `not ISO-BMFF is NotMp4`() {
        assertEquals(Mp4BoxWalk.Result.NotMp4, walk("OggS".toByteArray() + ByteArray(100)))
    }

    @Test
    fun `a real killed ffmpeg file (mdat size 0) is a cut-off to the end`() {
        val f = RepairFixtures.bytes("killed_ff_48k_mono.m4a")
        val r = walk(f) as Mp4BoxWalk.Result.CutOff
        assertEquals(f.size.toLong(), r.payloadEnd)
        assertEquals(false, r.byScan)
    }

    @Test
    fun `a malformed 64-bit box size before the mdat never overflows the position`() {
        val f = Mp4Fixtures.FTYP + byteArrayOf(0, 0, 0, 1) + "free".toByteArray() + byteArrayOf(0x7F, -1, -1, -1, -1, -1, -1, -1) +
            Mp4Fixtures.MDAT_HEADER + payload
        val r = walk(f)
        assertTrue("$r", r is Mp4BoxWalk.Result.CutOff || r == Mp4BoxWalk.Result.NoPayload || r == Mp4BoxWalk.Result.BadContainer)
        val neg = Mp4Fixtures.FTYP + byteArrayOf(0, 0, 0, 1) + "skip".toByteArray() + byteArrayOf(-1, -1, -1, -1, -1, -1, -1, -16) +
            Mp4Fixtures.MDAT_HEADER + payload
        val r2 = walk(neg)
        assertTrue("$r2", r2 is Mp4BoxWalk.Result.CutOff && (r2 as Mp4BoxWalk.Result.CutOff).byScan)
    }
}
