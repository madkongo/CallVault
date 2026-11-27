package com.baba.callvault.system.storage.repair

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §3c.1: the walker splits a raw AAC-LC stream back into its access units, exactly as the encoder wrote them, on real output of two
 * different encoders (mono and stereo; 48, 44.1 and 16 kHz).
 */
class AacRawParserTest {

    @Test
    fun `every frame length equals the encoder's own, on every fixture`() {
        RepairFixtures.ALL_AAC.forEach { name ->
            val f = RepairFixtures.aac(name)
            val walk = AacRawParser.forRate(f.rate)!!.walk(f.payload, 0, f.payload.size, channels = f.channels)
            assertEquals("$name frames", f.frames, walk.count)
            assertArrayEquals("$name lengths", f.sizes, walk.lengths.copyOf(walk.count))
            assertEquals("$name lost", 0L, walk.lostBytes)
            assertEquals("$name tail", 0L, walk.tailBytes)
            assertEquals("$name channels", f.channels, walk.channels)
        }
    }

    @Test
    fun `garbage is INVALID, never an exception`() {
        val rnd = java.util.Random(1)
        val junk = ByteArray(4096).also { rnd.nextBytes(it) }
        val p = AacRawParser.forRate(48_000)!!
        val walk = p.walk(junk, 0, junk.size)
        assertEquals(0, walk.count)
        assertEquals(junk.size.toLong(), walk.lostBytes)
    }

    @Test
    fun `a 4 KiB zero hole resyncs, losing the hole give or take one frame`() {
        val f = RepairFixtures.aac("aac_48k_stereo_ff.adts")
        val offsets = f.offsets()
        val at = offsets[100].toInt() + 37 // inside frame 100
        val hole = 4096
        val data = f.payload.copyOf().also { java.util.Arrays.fill(it, at, at + hole, 0) }
        val walk = AacRawParser.forRate(48_000)!!.walk(data, 0, data.size, channels = 2)
        assertTrue("lost ${walk.lostBytes}", walk.lostBytes in (hole - 1536).toLong()..(hole + 2L * 1536))
        assertTrue("walked on after the hole: ${walk.count}", walk.count > f.frames - 40)
    }

    @Test
    fun `a stream cut mid-frame ends with the half-written frame as tail, not loss`() {
        val f = RepairFixtures.aac("aac_48k_mono_ff.adts")
        val cut = f.offsets()[200].toInt() + f.sizes[200] / 2
        val walk = AacRawParser.forRate(48_000)!!.walk(f.payload, 0, cut, channels = 1)
        assertEquals(200, walk.count)
        assertEquals(0L, walk.lostBytes)
        assertEquals((f.sizes[200] / 2).toLong(), walk.tailBytes)
    }

    @Test
    fun `the 16 kHz stream does not parse at 48 kHz, so candidates separate`() {
        val f = RepairFixtures.aac("aac_16k_mono_ff.adts")
        val walk = AacRawParser.forRate(48_000)!!.walk(f.payload, 0, f.payload.size, channels = 1, maxFrames = 200)
        assertTrue("parsed ${walk.count} of 200 with lost ${walk.lostBytes}", walk.count < 200 || walk.lostBytes > 0)
    }
}
