/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.media.MediaCodec
import android.media.MediaExtractor

/**
 * MediaExtractor sample flags and MediaCodec buffer flags are two different sets that share some numbers: the
 * extractor's PARTIAL_FRAME (4) is the codec's END_OF_STREAM (4). Copying the extractor's value into a BufferInfo
 * handed to the muxer can therefore tell it the stream ended. Only the sync flag has the same meaning on both sides.
 */
object SampleFlags {
    /** The muxer flags for a sample read from a [MediaExtractor]: key frame when it is a sync sample, else none. */
    fun toBufferFlags(extractorFlags: Int): Int =
        if (extractorFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
}
