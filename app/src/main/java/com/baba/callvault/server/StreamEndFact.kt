/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines

/**
 * Whether one capture's scrcpy stream ended BEFORE it was told to stop, as an end of stream or an error, and when (BabApps #701). A capture that ends that
 * way leaves a file that stops mid-call, which only the debug log said. Used by the recorder's scrcpy session and by the app's own local one.
 */
internal class StreamEndFact(private val clock: () -> Long = android.os.SystemClock::elapsedRealtime) {
    enum class How { END_OF_STREAM, ERROR }

    private class End(val how: How, val afterMs: Long)

    private val startedAt = clock()
    @Volatile private var stopping = false
    @Volatile private var end: End? = null

    /** The capture is being stopped: an end from here on is the ordinary one. */
    fun stopping() { stopping = true }

    /** The stream ended; [error] as [com.baba.callvault.integrations.scrcpy.ScrcpyClient.AudioPacketListener.onStreamEnd] gives it (null: end of stream). */
    fun ended(error: String?) {
        if (stopping || end != null) return
        end = End(if (error == null) How.END_OF_STREAM else How.ERROR, clock() - startedAt)
    }

    /** The line for a stream that ended on its own, or null. */
    fun line(): SafeLine? = end?.let { SafeLine.of(RecorderLines.STREAM_ENDED_EARLY, Arg.code(it.how), Arg.ms(it.afterMs)) }
}
