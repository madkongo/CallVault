/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import java.io.IOException
import java.io.InputStream

/**
 * The body of a refused (non-2xx) cloud reply, read only so [FormatRefusal] can tell a refused container from any other
 * refusal (G10 §5.2).
 *
 * Bounded twice: at most [MAX_BYTES] (the rest is left unread) and its own [READ_TIMEOUT_MS], set before the stream is
 * opened. A timeout or any IOException gives an empty body, which reads as "no token" (NONE): an unread body never
 * becomes a verdict. The text stays in memory for the classifier only; it is never logged, stored or shown.
 */
internal object ErrorBody {

    const val MAX_BYTES = 4 * 1024
    const val READ_TIMEOUT_MS = 5_000

    /**
     * @param setReadTimeout applied with [READ_TIMEOUT_MS] before [open] (HttpURLConnection.setReadTimeout).
     * @param open the error stream (HttpURLConnection.getErrorStream), null when there is none.
     */
    fun read(setReadTimeout: (Int) -> Unit, open: () -> InputStream?): String = try {
        setReadTimeout(READ_TIMEOUT_MS)
        open()?.use { readUpTo(it) }?.toString(Charsets.UTF_8).orEmpty()
    } catch (e: IOException) {
        // SocketTimeoutException included. Never the message: the body is unread, and that is all we need to know.
        ""
    }

    /** The first [MAX_BYTES] bytes; a longer body is cut, never an error. */
    private fun readUpTo(input: InputStream): ByteArray {
        val out = ByteArray(MAX_BYTES)
        var filled = 0
        while (filled < MAX_BYTES) {
            val read = input.read(out, filled, MAX_BYTES - filled)
            if (read < 0) break
            filled += read
        }
        return out.copyOf(filled)
    }
}
