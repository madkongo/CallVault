/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/** A server-side capture position: [framePosition] frames captured at [nanoTime] (CLOCK_BOOTTIME), from `AudioRecord.getTimestamp`. */
internal class TakeoverTimestamp(val framePosition: Long, val nanoTime: Long)

/**
 * The part of an `AudioRecord` a takeover uses, so the feed and the gate are tested without a phone. The Android adapter is
 * [AudioRecordTakeoverRecord].
 */
internal interface TakeoverRecord {
    val audioSessionId: Int
    val bufferSizeInFrames: Int

    /** A blocking read of up to [size] bytes of PCM-16; a negative result is an AudioRecord error code. */
    fun read(buffer: ByteArray, offset: Int, size: Int): Int

    /** The server's position, or null when the platform cannot give one (`TKO_TS_UNAVAILABLE`). */
    fun timestamp(): TakeoverTimestamp?

    fun stop()

    fun release()
}
