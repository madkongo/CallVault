/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import java.io.File

/**
 * The Android media calls a repair makes (G02-E §3b.3, §3b.5-6, §3c.5), behind one seam so the decisions run on the JVM.
 * [AndroidRepairMedia] is the real one (MediaCodec, MediaMuxer, MediaExtractor, [com.baba.callvault.services.recording.PlayableFile]).
 */
interface RepairMedia {
    /** One access unit's bytes, by index, from wherever the frames live. */
    fun interface Frames { fun read(index: Int): ByteArray }

    data class DecodeCheck(
        val errors: Int,
        /** Output buffers that carried exactly 1024 samples per channel. */
        val goodFrames: Int,
        val outRate: Int,
        val outChannels: Int,
        val stopped: Boolean = false,
    )

    data class ReadBack(val samples: Int, val rate: Int, val channels: Int, val csd: ByteArray, val sample: (Int) -> ByteArray?)

    fun playable(file: File): Boolean

    /** Decodes [count] frames through an AAC decoder configured from [csd]; asks [shouldStop] every 500 frames. */
    fun decodeCheck(frames: Frames, count: Int, rate: Int, channels: Int, csd: ByteArray, shouldStop: () -> Boolean): DecodeCheck

    /** Writes [count] frames into a new MP4 at [out], with [ptsUs] per frame. False on any failure (the caller deletes [out]). */
    fun mux(out: File, frames: Frames, count: Int, ptsUs: (Int) -> Long, rate: Int, channels: Int, csd: ByteArray, shouldStop: () -> Boolean): Boolean

    /** The written file's track as an extractor sees it, with the samples at [wanted] read in one pass; null when it does not open. */
    fun readBack(file: File, wanted: IntArray): ReadBack?
}
