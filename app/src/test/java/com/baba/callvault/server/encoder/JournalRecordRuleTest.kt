package com.baba.callvault.server.encoder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import com.baba.callvault.media.journal.JournalSink
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * E8 through the real [MediaEncoderIo]: only buffers the muxer ACCEPTED get a size record, after the write; config, empty, a not-yet
 * started track and a write that throws get none. The clock stamp comes before the write. And a throwing or slow journal never stops
 * the encoder: [EncoderPump] still finishes the file (JournalNeverBlocksTest).
 */
class JournalRecordRuleTest {

    private class Rec : JournalSink {
        val events = ArrayList<String>()
        override fun format(rate: Int, channels: Int, csd: ByteArray, frameUs: Int) { events += "format:$rate:$channels:${csd.size}" }
        override fun beforeSample() { events += "stamp" }
        override fun afterSample(size: Int, ptsUs: Long) { events += "size:$size" }
        override fun close() { events += "close" }
    }

    private fun codec(sizes: IntArray, flags: IntArray): MediaCodec {
        val enc = mockk<MediaCodec>(relaxed = true)
        var i = -1
        every { enc.dequeueOutputBuffer(any(), any()) } answers {
            val info = firstArg<MediaCodec.BufferInfo>()
            i++
            if (i == 0) return@answers MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
            val k = i - 1
            // After the last buffer the codec answers end of stream, as a real one does once EOS was queued. Answering "try again"
            // for ever made EncoderPump.finish() spin dequeueOutputBuffer for its whole EOS_DRAIN_MS: about 770 000 calls in 3 s,
            // each recorded by mockk with a stack trace, ~1.3 GB live in one test JVM (the rf/g07b gate's OutOfMemoryError).
            if (k == sizes.size) { info.offset = 0; info.size = 0; info.flags = MediaCodec.BUFFER_FLAG_END_OF_STREAM; return@answers k }
            if (k > sizes.size) return@answers MediaCodec.INFO_TRY_AGAIN_LATER
            info.offset = 0; info.size = sizes[k]; info.flags = flags[k]; info.presentationTimeUs = k * 21_333L
            k
        }
        every { enc.getOutputBuffer(any()) } returns ByteBuffer.allocate(4096)
        val fmt = mockk<MediaFormat>(relaxed = true)
        every { fmt.getString(MediaFormat.KEY_MIME) } returns MediaFormat.MIMETYPE_AUDIO_AAC
        every { fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) } returns 48_000
        every { fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) } returns 2
        every { fmt.getByteBuffer("csd-0") } returns ByteBuffer.wrap(byteArrayOf(0x11, 0x90.toByte()))
        every { enc.outputFormat } returns fmt
        return enc
    }

    @Test
    fun `only accepted normal writes get records, after the write`() {
        val enc = codec(intArrayOf(2, 300, 0, 310, 320), intArrayOf(MediaCodec.BUFFER_FLAG_CODEC_CONFIG, 0, 0, 0, 0))
        val mux = mockk<MediaMuxer>(relaxed = true)
        every { mux.addTrack(any()) } returns 0
        var writes = 0
        every { mux.writeSampleData(any(), any(), any()) } answers { writes++; if (writes == 2) throw IllegalStateException("refused") }
        val rec = Rec()
        val io = MediaEncoderIo(enc, mux, rec)
        // A buffer before the muxer started: no record.
        io.writeAndRelease(99, 50, config = false, toMuxer = false)
        assertEquals(OutputEvent.FormatChanged, io.dequeueOutput(0))
        io.startMuxer()
        repeat(5) { k ->
            val ev = io.dequeueOutput(0) as OutputEvent.Buffer
            runCatching { io.writeAndRelease(ev.index, ev.size, ev.config, toMuxer = true) }
            if (k == 4) Unit
        }
        // config: none; 300 accepted; empty: none; 310 refused (threw): stamp only; 320 accepted.
        assertEquals(listOf("format:48000:2:2", "stamp", "size:300", "stamp", "stamp", "size:320"), rec.events)
        io.releaseMuxer()
        assertEquals("close", rec.events.last())
        verify(exactly = 3) { mux.writeSampleData(any(), any(), any()) }
    }

    @Test
    fun `a throwing journal never stops the pump - the file is finalised`() {
        val enc = codec(IntArray(50) { 200 }, IntArray(50))
        every { enc.dequeueInputBuffer(any()) } returns 0
        val mux = mockk<MediaMuxer>(relaxed = true)
        every { mux.addTrack(any()) } returns 0
        val lines = ArrayList<String>()
        val throwing = com.baba.callvault.media.journal.StreamJournalSink(object : java.io.OutputStream() {
            override fun write(b: Int) = throw java.io.IOException("disk")
            override fun write(b: ByteArray, off: Int, len: Int) = throw java.io.IOException("disk")
        }, { 0L }) { lines += it.render() }
        val pump = EncoderPump(MediaEncoderIo(enc, mux, throwing))
        repeat(10) { pump.feed(ByteArray(100), 100, it * 21_333L) }
        val end = pump.finish()
        assertTrue(end.muxStopOk)
        assertEquals(1, lines.size)
        verify(atLeast = 10) { mux.writeSampleData(any(), any(), any()) }
        // The drain ends on the codec's EOS, not on the EOS_DRAIN_MS deadline: no busy spin (counted, not timed).
        verify(atMost = 200) { enc.dequeueOutputBuffer(any(), any()) }
    }
}
