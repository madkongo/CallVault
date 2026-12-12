/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.templates.AdbLines

/** Why an origin is not [ShizukuOrigin.Proven]; each carries the words the log and the timeline say (no names, no numbers). */
internal enum class OriginWhy(val word: AdbLines) {
    /** No candidate install dir was found, or none was safe to hand to a shell. */
    NO_CANDIDATES(AdbLines.OW_NO_CANDIDATES),

    /** The read finished and no running process was started from a candidate's install dir. */
    NO_MATCH(AdbLines.OW_NO_MATCH),

    /** Two or more candidate dirs match: which one hosts the server is not known. */
    AMBIGUOUS(AdbLines.OW_AMBIGUOUS),

    /** The read threw something no typed reason covers. Every known failure has its own word below; this one should stay rare. */
    NO_ANSWER(AdbLines.OW_NO_ANSWER),

    /** The ADB shell could not be opened (the exception class is on the timeline, never its message). */
    SHELL_OPEN_FAILED(AdbLines.OW_SHELL_OPEN_FAILED),

    /** The shell opened and broke while its answer was read (the exception class is on the timeline). */
    SHELL_READ_FAILED(AdbLines.OW_SHELL_READ_FAILED),

    /** The read did not finish within its cap. */
    TIMED_OUT(AdbLines.OW_TIMED_OUT),

    /** An earlier origin read was still running, so no second one was started. */
    BUSY(AdbLines.OW_BUSY),

    /** The shell closed without a single byte of output. */
    EMPTY_OUTPUT(AdbLines.OW_EMPTY_OUTPUT),

    /** There was output, but not the end marker: a cut-off read. */
    NO_END_MARKER(AdbLines.OW_NO_END_MARKER),

    /** A server pid was found but its environment could not be opened by the shell. */
    UNREADABLE(AdbLines.OW_UNREADABLE),

    /** The package manager could not list the manager install dirs. */
    CANDIDATES_FAILED(AdbLines.OW_CANDIDATES_FAILED),

    /** There was no open ADB connection to read over (the read never opens one). */
    NO_CONNECTION(AdbLines.OW_NO_CONNECTION),

    /** The server runs as root: shell cannot read its environ, and a root server is not an adbd child. */
    ROOT_SERVER(AdbLines.OW_ROOT_SERVER),

    /** A call or a recording is up: no ADB work beyond the restart itself. */
    CALL(AdbLines.OW_CALL),

    /** The call state could not be read: an unreadable state is never "no call", but it is not "a call is up" either. */
    CALL_UNREADABLE(AdbLines.OW_CALL_UNREADABLE),

    /** No `shizuku_server` process was found to read: nothing to prove, so nothing starts. */
    NO_SERVER_PID(AdbLines.OW_NO_SERVER_PID),

    /** The heal was asked for without a sample (a caller that did not take one). */
    NOT_SAMPLED(AdbLines.OW_NOT_SAMPLED),
}

/**
 * What the running Shizuku server's own environment proved about where it was started from (W3-G13 §4.3, N2-044).
 * Only [Proven] lets the heal run a starter, and only from [Proven.dir].
 */
internal sealed class ShizukuOrigin {
    /** The server's `CLASSPATH` points into exactly one candidate install dir: that is the manager it was started from. */
    data class Proven(val dir: String) : ShizukuOrigin()

    /** The read finished and does not prove one dir (none, or several). The heal starts nothing. */
    data class Unproven(val why: OriginWhy) : ShizukuOrigin()

    /** The read could not be done or did not finish. The heal starts nothing. */
    data class Unknown(val why: OriginWhy, val cause: Throwable? = null) : ShizukuOrigin()

    /** The reason, or null for [Proven]. */
    val whyNot: OriginWhy? get() = when (this) {
        is Proven -> null
        is Unproven -> why
        is Unknown -> why
    }

    companion object {
        /** Two origins sampled for two merged heal requests: anything short of the same proven dir twice proves nothing (fail closed). */
        fun merge(older: ShizukuOrigin, newer: ShizukuOrigin): ShizukuOrigin = when {
            older is Proven && newer is Proven -> if (older.dir == newer.dir) newer else Unproven(OriginWhy.AMBIGUOUS)
            newer !is Proven -> newer
            else -> older
        }
    }
}
