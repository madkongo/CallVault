package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D2 slice (c), M3 and L1: the control pipe's records. */
class TakeoverCtlTest {
    private val all = listOf(
        TakeoverCtl.Event.First(123_456_789_000L, true, 48_000, 2),
        TakeoverCtl.Event.First(5L, false, 16_000, 1),
        TakeoverCtl.Event.Gap(96_000L, 4_800L, TakeoverCtl.GapKind.OVERRUN),
        TakeoverCtl.Event.Gap(0L, 1L, TakeoverCtl.GapKind.DROP),
        TakeoverCtl.Event.Restored(7L),
        TakeoverCtl.Event.End(1_000L, TakeoverCtl.EndReason.APP_GONE),
    )

    @Test
    fun `every event is exactly 24 bytes and round-trips`() {
        for (e in all) {
            val bytes = TakeoverCtl.encode(e)
            assertEquals(TakeoverCtl.RECORD_BYTES, bytes.size)
            assertEquals(e, TakeoverCtl.decode(bytes))
        }
    }

    @Test
    fun `a record split across two reads is parsed once, whole, never as invalid (L1)`() {
        val bytes = TakeoverCtl.encode(all[2])
        val d = TakeoverCtl.Decoder()
        assertTrue(d.feed(bytes, 10).isEmpty())
        assertEquals(10, d.pendingBytes)
        assertFalse(d.invalid)
        val rest = bytes.copyOfRange(10, bytes.size)
        assertEquals(listOf(all[2]), d.feed(rest, rest.size))
        assertEquals(0, d.pendingBytes)
    }

    @Test
    fun `several records in one read come out in order, and a trailing partial one waits`() {
        val d = TakeoverCtl.Decoder()
        val blob = TakeoverCtl.encode(all[0]) + TakeoverCtl.encode(all[4]) + TakeoverCtl.encode(all[5]).copyOf(5)
        assertEquals(listOf(all[0], all[4]), d.feed(blob, blob.size))
        assertEquals(5, d.pendingBytes)
    }

    @Test
    fun `an unknown type or an out-of-range value makes the decoder invalid for good`() {
        val bad = TakeoverCtl.encode(all[4]).also { it[3] = 9 } // type 9
        val d = TakeoverCtl.Decoder()
        assertTrue(d.feed(bad, bad.size).isEmpty())
        assertTrue(d.invalid)
        val good = TakeoverCtl.encode(all[4])
        assertTrue("nothing is read after an invalid record", d.feed(good, good.size).isEmpty())
    }

    @Test
    fun `values outside their ranges are not events`() {
        assertNull(TakeoverCtl.decode(TakeoverCtl.encode(TakeoverCtl.Event.First(1L, true, 1_000, 2)))) // rate too low
        assertNull(TakeoverCtl.decode(TakeoverCtl.encode(TakeoverCtl.Event.First(1L, true, 48_000, 3)))) // 3 channels
        assertNull(TakeoverCtl.decode(TakeoverCtl.encode(TakeoverCtl.Event.Gap(0L, 0L, TakeoverCtl.GapKind.DROP)))) // an empty gap
        assertNull(TakeoverCtl.decode(ByteArray(10)))
        val negFrame = TakeoverCtl.encode(TakeoverCtl.Event.Restored(1L)).also { it[4] = 0x80.toByte() } // a negative frame index
        assertNull(TakeoverCtl.decode(negFrame))
    }
}
