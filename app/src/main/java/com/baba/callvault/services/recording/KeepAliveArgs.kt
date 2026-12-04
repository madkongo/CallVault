/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines

/** Small typed arguments the keep-alive lines share (BabApps #484 R3). */
internal object KeepAliveArgs {
    /** `true` / `false`, or the word `unknown` for a value that could not be read: the bytes of `x ?: "unknown"`. */
    /** A count that arrives as a Long (minutes, seconds): clamped to Int, then capped by [Arg.count] itself. */
    fun count(v: Long): Arg = Arg.count(v.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt())

    /** A clock field written with two digits (`07`), the bytes of `HH`/`mm`/`ss`. */
    fun twoDigits(n: Int): Arg = if (n in 0..9) Arg.line(SafeLine.of(KeepAliveLines.DIGIT_PAD_0, Arg.count(n))) else Arg.count(n)

    /**
     * Why an ACCEPTED foreground start was allowed (#81): the battery exemption, the overlay permission, or, when neither is held,
     * some other system allowance (a bound NotificationListener gives the app a foreground-service-start exemption), so `exempt=false`
     * next to "started" is not read as a contradiction. Unreadable probes print `unknown`. Pass it as `Arg.code(...)`.
     */
    enum class AllowedBy { battery_exemption, overlay_permission, other_system_allowance, unknown }

    fun allowedBy(exempt: Boolean?, overlay: Boolean?): AllowedBy = when {
        exempt == true -> AllowedBy.battery_exemption
        overlay == true -> AllowedBy.overlay_permission
        exempt == false && overlay == false -> AllowedBy.other_system_allowance
        else -> AllowedBy.unknown
    }

    fun tri(b: Boolean?): Arg = if (b == null) Arg.line(SafeLine.of(KeepAliveLines.WORD_UNKNOWN)) else Arg.flag(b)

    /**
     * A failure class stored by its full name in a preference (a record of what failed before a process death): looked up in the
     * closed [ReportedFailureClasses] table, never loaded by name. A name outside the table prints `unrecognised`.
     */
    fun storedClass(fullName: String?): Arg {
        return fullName?.let { ReportedFailureClasses.storedArg(it) } ?: Arg.line(SafeLine.of(KeepAliveLines.WORD_UNRECOGNISED))
    }
}
