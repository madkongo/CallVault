/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/** A fixed word of a library line (a state, a stop reason): a template with no argument, passed as an argument of a longer one. */
internal object LibraryWords {
    fun word(t: LibraryLines): Arg = Arg.line(SafeLine.of(t))

    /** The class of a failure that was kept as its simple name (a string): a closed list, anything else reads `other`. */
    fun className(simpleName: String): Arg = word(
        when (simpleName) {
            "IllegalStateException" -> LibraryLines.CLASS_ILLEGAL_STATE
            "IllegalArgumentException" -> LibraryLines.CLASS_ILLEGAL_ARGUMENT
            "IOException" -> LibraryLines.CLASS_IO
            "RuntimeException" -> LibraryLines.CLASS_RUNTIME
            "SecurityException" -> LibraryLines.CLASS_SECURITY
            "NullPointerException" -> LibraryLines.CLASS_NULL_POINTER
            else -> LibraryLines.CLASS_OTHER
        },
    )

    /** A cloud checkpoint mode (`whole`, `container`, `wav`): the three words the run keeps its passes under. */
    fun passMode(mode: String): Arg = word(
        when (mode) {
            "whole" -> LibraryLines.CLOUD_MODE_WHOLE
            "container" -> LibraryLines.CLOUD_MODE_CONTAINER
            "wav" -> LibraryLines.CLOUD_MODE_WAV
            else -> LibraryLines.CLASS_OTHER
        },
    )

    /**
     * The key a refused cloud upload gets from our own table (FormatRefusal): a word, or two joined by `+`, or none. A key
     * that is not in the table reads `other`.
     */
    fun refusalToken(token: String?): Arg {
        if (token == null) return word(LibraryLines.CLOUD_TOKEN_NONE)
        val parts = token.split('+')
        if (parts.size == 2) return Arg.line(SafeLine.of(LibraryLines.CLOUD_TOKEN_JOIN, tokenWord(parts[0]), tokenWord(parts[1])))
        return tokenWord(token)
    }

    private fun tokenWord(key: String): Arg = word(
        when (key) {
            "status_415" -> LibraryLines.TOKEN_STATUS_415
            "file_format" -> LibraryLines.TOKEN_FILE_FORMAT
            "audio_format" -> LibraryLines.TOKEN_AUDIO_FORMAT
            "unsupported_file" -> LibraryLines.TOKEN_UNSUPPORTED_FILE
            "invalid_file" -> LibraryLines.TOKEN_INVALID_FILE
            "could_not_decode" -> LibraryLines.TOKEN_COULD_NOT_DECODE
            "codec" -> LibraryLines.TOKEN_CODEC
            "mime" -> LibraryLines.TOKEN_MIME
            "content_type" -> LibraryLines.TOKEN_CONTENT_TYPE
            "container" -> LibraryLines.TOKEN_CONTAINER
            "ogg" -> LibraryLines.TOKEN_OGG
            "m4a" -> LibraryLines.TOKEN_M4A
            "opus" -> LibraryLines.TOKEN_OPUS
            "language" -> LibraryLines.TOKEN_LANGUAGE
            "model" -> LibraryLines.TOKEN_MODEL
            "too_long" -> LibraryLines.TOKEN_TOO_LONG
            "duration" -> LibraryLines.TOKEN_DURATION
            "size" -> LibraryLines.TOKEN_SIZE
            else -> LibraryLines.CLASS_OTHER
        },
    )

    /** One of the call signals the transcription yield reads, by its fixed name; any other reads `other`. */
    fun signal(name: String): Arg = word(
        when (name) {
            "notice" -> LibraryLines.SIGNAL_NOTICE
            "voip" -> LibraryLines.SIGNAL_VOIP
            "managed" -> LibraryLines.SIGNAL_MANAGED
            "telecom" -> LibraryLines.SIGNAL_TELECOM
            "telephony" -> LibraryLines.SIGNAL_TELEPHONY
            "ring" -> LibraryLines.SIGNAL_RING
            "mode" -> LibraryLines.SIGNAL_MODE
            "appcall" -> LibraryLines.SIGNAL_APPCALL
            "voiceplayer" -> LibraryLines.SIGNAL_VOICEPLAYER
            "none" -> LibraryLines.SIGNAL_NONE
            else -> LibraryLines.CLASS_OTHER
        },
    )

    /**
     * Why the system stopped a run (`SystemStop.reason`): our own fixed words, or `stopReason=<code>` of the platform's stop
     * reason; anything else reads `other`.
     */
    fun stopReason(reason: String): Arg {
        val code = reason.removePrefix("stopReason=").takeIf { it != reason }?.toIntOrNull()
        if (code != null) return Arg.line(SafeLine.of(LibraryLines.STOP_REASON_STOPREASON, Arg.status(code)))
        return word(
            when (reason) {
                "worker stopped" -> LibraryLines.STOP_REASON_WORKER_STOPPED
                "cancelled" -> LibraryLines.STOP_REASON_CANCELLED
                "store unreadable" -> LibraryLines.STOP_REASON_STORE_UNREADABLE
                "SPURIOUS_ABORT" -> LibraryLines.STOP_REASON_SPURIOUS_ABORT
                "KICK" -> LibraryLines.STOP_REASON_KICK
                else -> LibraryLines.CLASS_OTHER
            },
        )
    }
}
