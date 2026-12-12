/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.FileDescriptor
import java.io.IOException
import java.io.OutputStream

/**
 * Writes into the recording's pipe, which the native drain has made non-blocking (review C117).
 *
 * The drain sets O_NONBLOCK on the recording's write end, and the channel relay writes through a duplicate that shares that
 * flag (one open file description). A plain stream write throws EAGAIN once the encoder lags by a pipe's worth, which killed
 * the relay and, one step later, the recording. Here a write that would block waits for room and tries again, in slices that
 * honour [cancel] and for a bounded total, so a dead encoder still ends it.
 *
 * [writeOnce] returns the bytes written or -1 when the pipe is full, and throws [IOException] for a real error;
 * [awaitWritable] waits one slice and says whether the pipe may have room.
 */
class RetryingFdWriter(
    private val writeOnce: (ByteArray, Int, Int) -> Int,
    private val awaitWritable: () -> Boolean,
    private val closeFd: () -> Unit,
    private val maxBlockedSlices: Int = DEFAULT_MAX_BLOCKED_SLICES,
) : OutputStream(), PcmChannelRelay.Cancellable {

    @Volatile private var cancelled = false
    private var closed = false

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        var done = 0
        var blocked = 0
        while (done < len) {
            if (cancelled) throw IOException("write cancelled")
            val n = writeOnce(b, off + done, len - done)
            if (n >= 0) {
                done += n
                blocked = 0
                continue
            }
            if (++blocked > maxBlockedSlices) throw IOException("the pipe stayed blocked for $maxBlockedSlices waits; the encoder is not reading")
            awaitWritable()
        }
    }

    /** Ends a write that is waiting; the descriptor is closed by [close], on the writing thread. */
    override fun cancel() { cancelled = true }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        closeFd()
    }

    companion object {
        /** About 30 s of 100 ms slices. */
        const val DEFAULT_MAX_BLOCKED_SLICES = 300
        private const val SLICE_MS = 100

        /** The real thing over [target] (the relay's own duplicate); [closeFd] closes it. */
        fun over(target: FileDescriptor, closeFd: () -> Unit): RetryingFdWriter = RetryingFdWriter(
            writeOnce = { b, o, l ->
                try {
                    Os.write(target, b, o, l)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EAGAIN) -1 else throw IOException("pipe write failed: ${e.message}", e)
                }
            },
            awaitWritable = {
                val poll = StructPollfd().apply { fd = target; events = OsConstants.POLLOUT.toShort() }
                try {
                    Os.poll(arrayOf(poll), SLICE_MS) > 0
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) false else throw IOException("pipe poll failed: ${e.message}", e)
                }
            },
            closeFd = closeFd,
        )
    }
}
