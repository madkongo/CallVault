package com.baba.callvault.data.merge

import android.media.MediaCodec
import android.media.MediaExtractor
import org.junit.Assert.assertEquals
import org.junit.Test

class SampleFlagsTest {
    @Test
    fun syncSampleBecomesKeyFrame() {
        assertEquals(MediaCodec.BUFFER_FLAG_KEY_FRAME, SampleFlags.toBufferFlags(MediaExtractor.SAMPLE_FLAG_SYNC))
    }

    @Test
    fun noFlagsStayNone() {
        assertEquals(0, SampleFlags.toBufferFlags(0))
    }

    @Test
    fun partialFrameIsNotReadAsEndOfStream() {
        // The extractor's PARTIAL_FRAME has the same number as the codec's END_OF_STREAM.
        assertEquals(0, SampleFlags.toBufferFlags(MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) and MediaCodec.BUFFER_FLAG_END_OF_STREAM)
    }

    @Test
    fun encryptedAndPartialAreDroppedButSyncKept() {
        val all = MediaExtractor.SAMPLE_FLAG_SYNC or MediaExtractor.SAMPLE_FLAG_ENCRYPTED or MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME
        assertEquals(MediaCodec.BUFFER_FLAG_KEY_FRAME, SampleFlags.toBufferFlags(all))
    }
}
