/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.encoder

/** What one output dequeue returned, without the Android types, so [EncoderPump] runs against a fake on the JVM. */
sealed interface OutputEvent {
    data object FormatChanged : OutputEvent
    data object TryAgain : OutputEvent
    /** Any other negative code (the deprecated output-buffers-changed): read again. */
    data object Other : OutputEvent
    data class Buffer(val index: Int, val size: Int, val config: Boolean, val eos: Boolean) : OutputEvent
}

/** The encoder and muxer calls the pump makes. [MediaEncoderIo] is the real one. */
interface EncoderIo {
    fun dequeueInput(timeoutUs: Long): Int
    fun queueInput(index: Int, data: ByteArray, length: Int, ptsUs: Long)
    fun queueEos(index: Int)
    fun dequeueOutput(timeoutUs: Long): OutputEvent
    /** Adds the track from the encoder's output format and starts the muxer. */
    fun startMuxer()
    /** Writes the buffer to the muxer when [toMuxer] (and it is not config data and not empty), then releases it. */
    fun writeAndRelease(index: Int, size: Int, config: Boolean, toMuxer: Boolean)
    fun stopCodec()
    fun releaseCodec()
    /** Writes the container trailer; throws when it could not. */
    fun stopMuxer()
    fun releaseMuxer()
}
