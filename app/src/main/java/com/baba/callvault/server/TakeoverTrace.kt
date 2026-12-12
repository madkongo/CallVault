/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.ArrayDeque

/**
 * What the recorder did during a takeover, as closed words and two small numbers (design §3.9, the `TKO_*` lines). The
 * recorder process has no always-on log of its own (AppLogger there is debug-only), so these lines are kept here and the app
 * reads them back with `diagnosticDump("takeover_trace")` when a takeover ends; the app then writes them to its always-on log.
 * One line is `v1;EVENT;CODE;a;b`: no names, no paths, no text from Android.
 */
internal class TakeoverTrace(private val max: Int = MAX_LINES) {
    enum class Event { PRECOND, PROOF, MODE, OPEN, LOST, TS_UNAVAILABLE, RESTORED, FEED_END, LATE_OPEN_DISPOSED, STRAY_BUSY_TAKEOVER, STOPPED }

    private val lines = ArrayDeque<String>()

    @Synchronized
    fun note(event: Event, code: Enum<*>? = null, a: Long = 0L, b: Long = 0L) {
        if (lines.size >= max) lines.removeFirst()
        lines.addLast("$VERSION;${event.name};${code?.name ?: "NONE"};$a;$b")
    }

    /** Every line, oldest first, newline-separated; the dump the app reads. Empty when nothing happened. */
    @Synchronized
    fun dump(): String = lines.joinToString("\n")

    @Synchronized
    fun clear() = lines.clear()

    companion object {
        const val DUMP_KEY = "takeover_trace"
        const val VERSION = "v1"
        const val MAX_LINES = 64
    }
}
