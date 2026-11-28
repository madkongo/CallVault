/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

/**
 * The capture route the recorder itself reports (G12-A1, design §2.3, #278), read from its `captureDiagnostics()` answer at
 * release. The always-on "capture path:" line names the path the app ASKED for; this says what the recorder ACTUALLY took,
 * from its own `path=` line ([com.baba.callvault.server.CaptureRoute]); the local scrcpy-over-ADB path, with no recorder to
 * ask, writes `actual=local scrcpy (no recorder)` itself. So a phone whose direct capture never works is seen
 * in a report with logging off.
 *
 * Pure. The answer may carry other parts (capture levels, the finish line, the recovery summary): only lines starting `path=`
 * are read. The recorder's exception text is never printed: a failed direct start keeps its class name only, and a shape not
 * listed is `unrecognised` (the raw line stays in the debug log).
 */
object RouteRead {

    const val NO_ANSWER = "unknown (no answer)"
    const val NOT_REPORTED = "not reported (older recorder or app-call mix)"
    const val UNRECOGNISED = "unrecognised"

    private const val PREFIX = "path="
    private const val DIRECT = "path=direct"
    private const val UNSUPPORTED = "path=scrcpy (direct capture not supported here)"
    private const val FAILED_HEAD = "path=scrcpy (direct failed: "
    private val CLASS_NAME = Regex("""[A-Za-z_$][\w$]{0,63}""")

    /** What `actual=` says for [diagnostics] (null: no answer, or the binder threw). */
    fun of(diagnostics: String?): String {
        if (diagnostics == null) return NO_ANSWER
        val paths = diagnostics.lineSequence().map { it.trim() }.filter { it.startsWith(PREFIX) }.toList()
        val first = paths.firstOrNull() ?: return NOT_REPORTED
        val read = one(first)
        return if (paths.size > 1) "$read (+${paths.size - 1} more)" else read
    }

    private fun one(line: String): String = when {
        line == DIRECT -> "direct"
        line == UNSUPPORTED -> "scrcpy (direct not supported)"
        line.startsWith(FAILED_HEAD) -> {
            // `<Class>: <message>` or `<Class>` alone: the class only; anything that is not a plain class name is not printed.
            val cls = line.removePrefix(FAILED_HEAD).substringBefore(':').substringBefore(')').trim()
            if (CLASS_NAME.matches(cls)) "scrcpy (direct failed: $cls)" else "scrcpy (direct failed: $UNRECOGNISED)"
        }
        else -> UNRECOGNISED
    }
}
