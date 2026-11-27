/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

/**
 * [AacRawParser.walk] over a file through a 1 MiB sliding window (G02-E §3c.4), so an hour-long payload is never held in memory.
 * Same rules: a resync up to [AacRawParser.RESYNC_WINDOW] ahead needing [AacRawParser.RESYNC_RUN] frames in a row; a frame cut by the
 * end of the payload is the half-written tail, not loss; [shouldStop] every [AacRawParser.STOP_CHECK_FRAMES] frames.
 */
internal class AacFileWalk(private val parser: AacRawParser, private val read: Mp4BoxWalk.ReadAt) {

    private val window = ByteArray(WINDOW)
    private var wStart = 0L
    private var wLen = 0

    /** Bytes the walker may need past a frame start: a resync's window plus its run of frames. */
    private val lookahead = AacRawParser.RESYNC_WINDOW + (AacRawParser.RESYNC_RUN + 1) * AacRawParser.MAX_FRAME_BYTES

    private fun ensure(pos: Long, end: Long) {
        val have = wStart + wLen
        if (pos >= wStart && (pos + lookahead <= have || have >= end)) return
        wStart = pos
        val want = minOf(WINDOW.toLong(), end - pos).toInt()
        wLen = if (want <= 0) 0 else maxOf(0, read.read(pos, window, want))
    }

    private fun lenAt(pos: Long, end: Long, channels: Int): Int {
        ensure(pos, end)
        val rel = (pos - wStart).toInt()
        val relEnd = minOf(wLen.toLong(), end - wStart).toInt()
        if (rel >= relEnd) return AacRawParser.TRUNCATED
        return parser.checked(window, rel, relEnd, channels)
    }

    fun walk(start: Long, end: Long, channels: Int = 0, maxFrames: Int = Int.MAX_VALUE, shouldStop: () -> Boolean = { false }): AacRawParser.Walk {
        var offsets = LongArray(1024)
        var lengths = IntArray(1024)
        var n = 0
        var pos = start
        var lost = 0L
        var tail = 0L
        var firstChannels = 0
        var stopped = false
        while (pos < end && n < maxFrames) {
            if (n % AacRawParser.STOP_CHECK_FRAMES == 0 && n > 0 && shouldStop()) { stopped = true; break }
            val len = lenAt(pos, end, channels)
            if (len > 0) {
                if (n == AacRawParser.MAX_FRAMES) { lost += end - pos; break } // a bound no real call reaches (over 24 h at 48 kHz)
                if (n == offsets.size) { offsets = offsets.copyOf(minOf(n * 2, AacRawParser.MAX_FRAMES)); lengths = lengths.copyOf(minOf(n * 2, AacRawParser.MAX_FRAMES)) }
                if (n == 0) firstChannels = parser.firstElementChannels
                offsets[n] = pos; lengths[n] = len; n++
                pos += len
                continue
            }
            if (len == AacRawParser.TRUNCATED && end - pos <= AacRawParser.MAX_FRAME_BYTES) { tail = end - pos; break }
            val resync = resync(pos + 1, end, channels)
            if (resync < 0) { lost += end - pos; break }
            lost += resync - pos
            pos = resync
        }
        return AacRawParser.Walk(offsets, lengths, n, lost, tail, firstChannels, stopped)
    }

    private fun resync(from: Long, end: Long, channels: Int): Long {
        val last = minOf(end - 1, from + AacRawParser.RESYNC_WINDOW)
        var q = from
        while (q <= last) {
            var p = q
            var ok = 0
            while (ok < AacRawParser.RESYNC_RUN) {
                val len = lenAt(p, end, channels)
                if (len <= 0) break
                p += len; ok++
            }
            if (ok == AacRawParser.RESYNC_RUN) return q
            q++
        }
        return -1
    }

    private companion object { const val WINDOW = 1 shl 20 }
}
