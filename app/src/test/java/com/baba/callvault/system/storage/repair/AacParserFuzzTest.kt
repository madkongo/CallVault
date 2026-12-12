package com.baba.callvault.system.storage.repair

import org.junit.Assert.assertTrue
import org.junit.Test

/** L5: hostile input never throws, never runs away, and never yields a frame over the cap. */
class AacParserFuzzTest {

    @Test
    fun `10000 seeded random and mutated inputs`() {
        val started = System.nanoTime()
        val rnd = java.util.Random(20261127)
        val real = RepairFixtures.aac("aac_48k_stereo_ff.adts").payload
        val parsers = AacRawParser.CANDIDATE_RATES.map { AacRawParser.forRate(it)!! }
        repeat(10_000) { i ->
            val len = 1 + rnd.nextInt(if (i % 10 == 0) 64 * 1024 else 4096)
            val data = if (i % 2 == 0) ByteArray(len).also { rnd.nextBytes(it) } else {
                val from = rnd.nextInt(real.size - 1)
                val chunk = real.copyOfRange(from, minOf(real.size, from + len))
                repeat(1 + rnd.nextInt(16)) { chunk[rnd.nextInt(chunk.size)] = rnd.nextInt(256).toByte() }
                chunk
            }
            val p = parsers[i % parsers.size]
            val walk = p.walk(data, 0, data.size)
            for (k in 0 until walk.count) assertTrue(walk.lengths[k] in 1..AacRawParser.MAX_FRAME_BYTES)
        }
        val secs = (System.nanoTime() - started) / 1e9
        assertTrue("took $secs s", secs < 30.0)
    }
}
