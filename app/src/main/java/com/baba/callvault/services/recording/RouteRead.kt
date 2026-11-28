/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.system.diagnostics.CallWords
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines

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

    /**
     * [of] as a typed argument (BabApps #484, R1), the same words. The one value that is the recorder's own text is the failed
     * direct start's class name: it arrives as a name only (the Throwable lives in the recorder's process), so it is resolved to
     * a Throwable class of the platform ([FAILURE_PACKAGES], loaded without initialising) and printed through [Arg.cls]; a name
     * that resolves to nothing there reads `unrecognised`. No String goes into a line.
     */
    fun arg(diagnostics: String?): Arg {
        if (diagnostics == null) return CallWords.word(CallLines.ROUTE_NO_ANSWER)
        val paths = diagnostics.lineSequence().map { it.trim() }.filter { it.startsWith(PREFIX) }.toList()
        val first = paths.firstOrNull() ?: return CallWords.word(CallLines.ROUTE_NOT_REPORTED)
        val read = oneArg(first)
        return if (paths.size > 1) Arg.line(SafeLine.of(CallLines.ROUTE_MORE, read, Arg.count(paths.size - 1))) else read
    }

    private fun oneArg(line: String): Arg = when {
        line == DIRECT -> CallWords.word(CallLines.ROUTE_DIRECT)
        line == UNSUPPORTED -> CallWords.word(CallLines.ROUTE_SCRCPY_UNSUPPORTED)
        line.startsWith(FAILED_HEAD) -> {
            val cls = line.removePrefix(FAILED_HEAD).substringBefore(':').substringBefore(')').trim()
            val resolved = if (CLASS_NAME.matches(cls)) failureClass(cls) else null
            if (resolved != null) Arg.line(SafeLine.of(CallLines.ROUTE_SCRCPY_FAILED, Arg.cls(resolved)))
            else Arg.line(SafeLine.of(CallLines.ROUTE_SCRCPY_FAILED, CallWords.word(CallLines.ROUTE_UNRECOGNISED)))
        }
        else -> CallWords.word(CallLines.ROUTE_UNRECOGNISED)
    }

    private val FAILURE_PACKAGES = listOf(
        "java.lang.", "java.io.", "java.util.", "java.util.concurrent.", "java.net.", "java.lang.reflect.", "android.os.", "android.system.",
        "android.util.",
    )

    /** The platform Throwable class whose simple name is [simple], or null. Loaded, never initialised. */
    private fun failureClass(simple: String): kotlin.reflect.KClass<*>? = FAILURE_PACKAGES.firstNotNullOfOrNull { pkg ->
        runCatching { Class.forName(pkg + simple, false, RouteRead::class.java.classLoader) }.getOrNull()
            ?.takeIf { Throwable::class.java.isAssignableFrom(it) }
            ?.kotlin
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
