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
import com.baba.callvault.utils.safelog.SafeWire
import com.baba.callvault.utils.safelog.templates.RecorderLines

/**
 * Which capture path a carrier call took, as the first line of the capture health the app writes to its log (review
 * C131). The daemon used to log a switch to scrcpy only in its own ring, so a phone whose direct capture never worked
 * was never recognised from a report.
 */
internal object CaptureRoute {

    private const val MAX_REASON = 120

    fun direct(): String = "path=direct"

    fun scrcpyDirectUnsupported(): String = "path=scrcpy (direct capture not supported here)"

    /** A root recorder with no root-only folder for the scrcpy server: scrcpy did not run (W3-G13 §4.2). */
    fun scrcpyRefused(): String = "path=scrcpy refused (no root-only folder)"

    /**
     * What a start that opened no capture answers beside its finish line (BabApps #701): [route] (the scrcpy refusal, when there was one), then the class and
     * place of what failed last and of the direct capture before it, as one typed field an older app leaves unread.
     */
    fun notOpened(route: String, failed: Throwable?, direct: Throwable?): String {
        if (failed == null) return route
        val why = if (direct == null) SafeLine.of(RecorderLines.CAPTURE_NOT_OPENED, Arg.failure(failed))
        else SafeLine.of(RecorderLines.CAPTURE_NOT_OPENED_AFTER_DIRECT, Arg.failure(failed), Arg.failure(direct))
        return listOf(route, SafeWire.encode(why)).filter { it.isNotEmpty() }.joinToString("\n")
    }

    fun scrcpyAfterDirectFailure(error: Throwable): String =
        "path=scrcpy (direct failed: ${CaptureRecoveryLog.reason(error).take(MAX_REASON)})"
}
