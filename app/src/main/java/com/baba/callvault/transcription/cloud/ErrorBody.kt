/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import java.io.IOException
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import java.io.InputStream
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The body of a refused (non-2xx) cloud reply, read only so [FormatRefusal] can tell a refused container from any other
 * refusal (G10 §5.2).
 *
 * Bounded twice: at most [MAX_BYTES] (the rest is left unread) and [READ_TIMEOUT_MS] IN TOTAL: set as the read timeout
 * before the stream is opened, then lowered before each read to the time left, and checked as a deadline between reads, so a body that drips a byte at a time still ends. A timeout or any IOException gives an empty body, which reads as "no token" (NONE): an unread body never
 * becomes a verdict. The text stays in memory for the classifier only; it is never logged, stored or shown.
 */
internal object ErrorBody {

    const val MAX_BYTES = 4 * 1024
    const val READ_TIMEOUT_MS = 5_000

    /**
     * @param setReadTimeout applied with [READ_TIMEOUT_MS] before [open] (HttpURLConnection.setReadTimeout).
     * @param deadlineMs the total time allowed; the watchdog fires after it (tests shorten it).
     * @param onDeadline called by the watchdog thread when the deadline passes with the read still going: the caller closes the
     *   connection (HttpURLConnection.disconnect), which unblocks a parked read. Changing a read timeout on a stream that is already
     *   open is not enough on every platform, so the deadline is enforced from outside the read. The error stream is closed too.
     * @param open the error stream (HttpURLConnection.getErrorStream), null when there is none.
     */
    fun read(
        setReadTimeout: (Int) -> Unit,
        nowMs: () -> Long = ::monotonicMs,
        deadlineMs: Long = READ_TIMEOUT_MS.toLong(),
        onDeadline: () -> Unit = {},
        open: () -> InputStream?,
    ): String {
        val fired = AtomicBoolean(false)
        var watched: InputStream? = null
        val watchdog = object : TimerTask() {
            override fun run() {
                // Nothing may escape: an exception thrown here kills the shared Timer thread, and every later
                // schedule() would then throw (review rv-i7-b3 round 2).
                try {
                    fired.set(true)
                    AppLogger.w(TAG, SafeLine.of(UiLines.CLOUD_ERROR_BODY_DEADLINE).render())
                    try { watched?.close() } catch (e: IOException) { /* the read below ends with its own IOException */ }
                    onDeadline()
                } catch (e: Exception) {
                    /* the connection is already going away; the read below ends on its own deadline check */
                }
            }
        }
        return try {
            setReadTimeout(READ_TIMEOUT_MS)
            val deadline = nowMs() + deadlineMs
            val stream = open()
            watched = stream
            if (stream == null) return ""
            WATCHDOGS.schedule(watchdog, deadlineMs)
            // A body cut by the watchdog is unread, never a part of it: a cut body could drop a token.
            stream.use { readUpTo(it, setReadTimeout, nowMs, deadline) }.toString(Charsets.UTF_8).takeUnless { fired.get() }.orEmpty()
        } catch (e: IOException) {
            // SocketTimeoutException included. Never the message: the body is unread, and that is all we need to know.
            ""
        } finally {
            watchdog.cancel()
        }
    }

    private const val TAG = "CV:ErrorBody"

    /** One daemon thread for every watchdog; a body is read only after a refused reply, so it is idle almost always. */
    private val WATCHDOGS by lazy { Timer("cv-errorbody-watchdog", true) }

    private fun monotonicMs(): Long = System.nanoTime() / NANOS_PER_MS

    private const val NANOS_PER_MS = 1_000_000L

    /** The first [MAX_BYTES] bytes; a longer body is cut, never an error. */
    private fun readUpTo(input: InputStream, setReadTimeout: (Int) -> Unit, nowMs: () -> Long, deadline: Long): ByteArray {
        val out = ByteArray(MAX_BYTES)
        var filled = 0
        while (filled < MAX_BYTES) {
            // Past the total deadline the body is unread (UNKNOWN), never a part of it: a cut body could drop a token.
            val left = deadline - nowMs()
            if (left < 0) throw java.net.SocketTimeoutException("error body deadline")
            // Row 104 (#528): this read may block only for the time that is left, never a fresh 5 s past the deadline.
            setReadTimeout(left.coerceIn(1L, READ_TIMEOUT_MS.toLong()).toInt())
            val read = input.read(out, filled, MAX_BYTES - filled)
            if (read < 0) break
            filled += read
        }
        return out.copyOf(filled)
    }
}
