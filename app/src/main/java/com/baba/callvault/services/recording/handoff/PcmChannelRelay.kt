/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.PcmDownmix
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Converts interleaved PCM-16 between one and two channels (review C117).
 *
 * The encoder of a handoff recording is built for the first capture's channel count. A capture rebuilt mid-call can come
 * back in the other shape (the recorder's re-arm walks stereo then mono), and its frames drained into the same encoder play
 * at double or half speed. Converting to the first shape keeps one recording, whole, at the right speed. Mono to stereo
 * duplicates; stereo to mono averages, as the encoder's own downmix does.
 */
object PcmChannelConverter {

    /**
     * Converts the whole frames of [src] ([srcLen] bytes, a multiple of the source frame size; a trailing partial frame is
     * ignored) into [dst] and returns the bytes written. [dst] needs room for twice [srcLen] when widening.
     */
    fun convert(src: ByteArray, srcLen: Int, fromChannels: Int, toChannels: Int, dst: ByteArray): Int {
        require(fromChannels in 1..2 && toChannels in 1..2) { "only mono and stereo are supported ($fromChannels -> $toChannels)" }
        val wholeBytes = srcLen - srcLen % (fromChannels * SAMPLE_BYTES)
        return when {
            fromChannels == toChannels -> { System.arraycopy(src, 0, dst, 0, wholeBytes); wholeBytes }
            fromChannels == 2 -> PcmDownmix.stereoToMono(src, wholeBytes, dst)
            else -> {
                var si = 0
                var di = 0
                while (si < wholeBytes) {
                    dst[di] = src[si]; dst[di + 1] = src[si + 1]
                    dst[di + 2] = src[si]; dst[di + 3] = src[si + 1]
                    si += SAMPLE_BYTES; di += 2 * SAMPLE_BYTES
                }
                di
            }
        }
    }

    private const val SAMPLE_BYTES = 2
}

/**
 * Reads PCM of [fromChannels] from [input] until it ends and writes it as [toChannels] to [output], on its own thread.
 *
 * Sits between a rebuilt capture's pipe and the recording's original pipe, so the encoder keeps reading one stream in one
 * shape. It closes [input] and [output] when it is done, so [output] must be the relay's own duplicate of the pipe's write
 * end, never the original (the pipe's owner closes that, once). Its one raw thread is the named owner
 * in the threading policy: it lives for one capture segment and ends with the segment's pipe.
 */
class PcmChannelRelay(
    private val input: InputStream,
    private val output: OutputStream,
    private val fromChannels: Int,
    private val toChannels: Int,
    private val fromRate: Int = 0,
    private val toRate: Int = 0,
) {
    private val done = CountDownLatch(1)

    fun start() {
        Thread {
            try {
                run()
            } catch (e: IOException) {
                if (cancelled) {
                    AppLogger.i(TAG, "channel conversion cancelled")
                } else {
                    // The encoder is gone or the pipe broke: ending here closes our read end, so the native drain sees a broken pipe.
                    AppLogger.w(TAG, "channel conversion ended: ${e.message}")
                }
            } catch (e: RuntimeException) {
                AppLogger.e(TAG, "channel conversion failed: ${e.message}", e)
            } finally {
                runCatching { input.close() }
                runCatching { output.close() }
                done.countDown()
            }
        }.apply { isDaemon = true; name = "cv-handoff-convert" }.start()
    }

    /** Waits for the relay to finish; false when it had not within [timeoutMs]. */
    fun awaitDone(timeoutMs: Long): Boolean = done.await(timeoutMs, TimeUnit.MILLISECONDS)

    /** An output that can be told to give up a write that is waiting (see [RetryingFdWriter]). */
    interface Cancellable { fun cancel() }

    @Volatile private var cancelled = false

    /**
     * Gives up: a write that is waiting is told to stop and the input is closed, which unblocks a read that is waiting.
     * The relay then ends on its own thread, closing both ends there.
     */
    fun cancel() {
        cancelled = true
        (output as? Cancellable)?.cancel()
        runCatching { input.close() }
    }

    /** Read after awaitDone. Resampling can change the frame count. */
    var outputBytes = 0L
        private set

    private fun run() {
        val frameBytes = fromChannels * 2
        val buf = ByteArray(CHUNK_BYTES)
        val out = ByteArray(CHUNK_BYTES * 2)
        val resampler = if (fromRate > 0 && toRate > 0 && fromRate != toRate) PcmResampler(toChannels, fromRate, toRate) else null
        var held = 0 // bytes of a split frame carried over from the last read
        while (true) {
            val n = input.read(buf, held, buf.size - held)
            if (n < 0) return // end of segment; a trailing partial frame is dropped
            val total = held + n
            val whole = total - total % frameBytes
            if (whole > 0) {
                val written = PcmChannelConverter.convert(buf, whole, fromChannels, toChannels, out)
                val data = resampler?.process(out, written)
                val count = data?.size ?: written
                output.write(data ?: out, 0, count)
                outputBytes += count
            }
            held = total - whole
            if (held > 0) System.arraycopy(buf, whole, buf, 0, held)
        }
    }

    private companion object {
        const val TAG = "CV:HandoffConvert"
        const val CHUNK_BYTES = 8192
    }
}
