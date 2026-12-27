/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.echo

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines

/**
 * [EchoAligner] for the capture loop: never allowed to break a recording. If it throws once, the far
 * side passes through raw for the rest of the call, exactly as before this existed.
 */
class SafeFarAligner(
    chunkBytes: Int,
    private val aligner: EchoAligner = EchoAligner(),
    private val log: (SafeLine) -> Unit,
) {

    private val out = ByteArray(chunkBytes)
    private var failed = false
    private var loggedDelay = 0
    private var notFoundLogged = false

    /** The delay the last chunk was mixed with, in 48 kHz frames; 0 after a failure, when the far side passes through raw. */
    val liveDelayFrames: Int get() = if (failed) 0 else aligner.appliedDelayFrames

    /** See [EchoAligner.settledAtEnd]; null when the line-up failed, so whether there was a late copy is not known. Never throws. */
    fun settledAtEnd(): Int? = if (failed) null else runCatching { aligner.settledAtEnd() }.getOrNull()

    /** The far chunk to mix: lined up with its leak into [near], or [far] itself. */
    fun align(near: ByteArray, far: ByteArray): ByteArray {
        if (failed) return far
        return try {
            aligner.alignFar(near, far, out)
            if (aligner.appliedDelayFrames != loggedDelay) {
                loggedDelay = aligner.appliedDelayFrames
                log(SafeLine.of(RecorderLines.RS_ECHO_FOUND, Arg.dec(aligner.appliedDelayMs, 1), Arg.line(aligner.lastEstimateLine)))
            }
            logOnceIfNothingSettled()
            out
        } catch (t: Throwable) {
            failed = true
            log(SafeLine.of(RecorderLines.RS_ECHO_FAILED, Arg.cls(t)))
            far
        }
    }

    /** Says once per capture that the search ran and settled nothing: a report of echo must not meet silence here (#698). */
    private fun logOnceIfNothingSettled() {
        if (notFoundLogged || loggedDelay != 0 || aligner.searches < NOT_FOUND_AFTER_SEARCHES) return
        notFoundLogged = true
        log(SafeLine.of(RecorderLines.RS_ECHO_NOT_FOUND, Arg.count(aligner.searches), Arg.line(aligner.lastEstimateLine)))
    }

    private companion object {
        /** One search a second while the far side talks, so about a minute of far speech. */
        const val NOT_FOUND_AFTER_SEARCHES = 60
    }
}
