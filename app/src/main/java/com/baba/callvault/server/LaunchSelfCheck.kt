/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.integrations.adb.ShellOutputRead
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * W3-G06 §5.3 (b) (G06-D, BabApps #277): a launch that sent no binder says nothing about WHY. This runs the same class through the same
 * `app_process` with `--selfcheck` (RecorderServer's main answers it before any state, looper or delivery) and says what came back.
 *
 * - **When:** after a bring-up that launched and got no binder, never on a call's bring-up, never while the heavy ADB lock is held (the
 *   caller runs it after the launcher returned), and until it has given a VERDICT, once per app process per APK path ([isDue]). A check that
 *   did not run to a verdict (no live connection, the shell busy or cut short) uses an attempt, and at most [MAX_ATTEMPTS] are made, so one
 *   "not run" never uses up the only check, and none repeats without end (G06-D r2 M3, checklist Q1).
 * - **What it reads:** at most [READ_CAP_MS], and at most [SHAPE_BYTES] characters of output reach [shape].
 * - **Result:** OK, CLASS_NOT_FOUND, NO_OUTPUT, TIMED_OUT or UNRECOGNISED_OUTPUT. The last keeps a TOKEN SHAPE (Q27): up to [MAX_WORDS] tokens, each a
 *   closed word ([Token]): a known word (`Error`, `Exception`, `denied`, `not`, `found`, `avc`), the owner of a class name (`java.`, `android.`,
 *   `dalvik.`), a number, a path or another word. The text itself never reaches the line: no skeleton, so no number, path or name can leak.
 *   The shaper is a one-pass scanner with no regular expression, linear in at most 4 KB (Q33).
 */
internal object LaunchSelfCheck {
    const val READ_CAP_MS = 3_000L
    const val SHAPE_BYTES = 4_096
    const val MAX_WORDS = 12

    /** Attempts that did not reach a verdict, per APK path and process: the first one and one more. */
    const val MAX_ATTEMPTS = 2
    private const val FQCN = "com.baba.callvault.server.RecorderServer"
    private const val OK_MARKER = "cv\u002dselfcheck ok"

    enum class Result { OK, CLASS_NOT_FOUND, NO_OUTPUT, TIMED_OUT, UNRECOGNISED_OUTPUT }

    /** One token of the output, as a closed word. */
    enum class Token(val text: String) {
        ERROR("Error"), EXCEPTION("Exception"), DENIED("denied"), NOT("not"), FOUND("found"), AVC("avc"),
        CLASS_JAVA("java."), CLASS_ANDROID("android."), CLASS_DALVIK("dalvik."),
        NUMBER("#"), PATH("/\u2026"), WORD("_"),
    }

    data class Verdict(val result: Result, val shape: List<Token>)

    /** The command: the launch command's own CLASSPATH and `app_process`, with the argument main answers first. No secret, no stdin. */
    fun command(apk: String): String = "CLASSPATH=$apk app_process / $FQCN ${RecorderProcessFilter.SELF_CHECK_ARG}"

    private val NOT_FOUND_WORDS = listOf("ClassNotFoundException", "NoClassDefFoundError", "Didn't find class")

    /** Pure: what [output] (null = nothing could be read) and whether the read hit its cap say. */
    fun classify(output: String?, timedOut: Boolean): Verdict {
        val text = output.orEmpty()
        return when {
            text.contains(OK_MARKER) -> Verdict(Result.OK, emptyList())
            NOT_FOUND_WORDS.any { text.contains(it) } -> Verdict(Result.CLASS_NOT_FOUND, emptyList())
            timedOut -> Verdict(Result.TIMED_OUT, emptyList())
            text.isBlank() -> Verdict(Result.NO_OUTPUT, emptyList())
            else -> Verdict(Result.UNRECOGNISED_OUTPUT, shape(text))
        }
    }

    /** The token shape of [text] (see the class doc). Reads at most [SHAPE_BYTES] characters. */
    fun shape(text: String): List<Token> {
        val head = if (text.length > SHAPE_BYTES) text.substring(0, SHAPE_BYTES) else text
        val out = ArrayList<Token>()
        var i = 0
        while (i < head.length && out.size < MAX_WORDS) {
            while (i < head.length && head[i].isWhitespace()) i++
            val start = i
            while (i < head.length && !head[i].isWhitespace()) i++
            if (i > start) out.add(tokenOf(head.substring(start, i)))
        }
        return out
    }

    private fun tokenOf(raw: String): Token {
        val word = raw.trimEnd(':', ',', ';', '.', ')', '(')
        if (word.isEmpty()) return Token.WORD
        if (word[0] == '/') return Token.PATH
        val known = Token.entries.firstOrNull { it.ordinal <= Token.AVC.ordinal && it.text == word }
        if (known != null) return known
        val classWord = word.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '$' }
        if (classWord) {
            if (word.startsWith("java.")) return Token.CLASS_JAVA
            if (word.startsWith("android.")) return Token.CLASS_ANDROID
            if (word.startsWith("dalvik.")) return Token.CLASS_DALVIK
        }
        return if (word.any { it.isDigit() }) Token.NUMBER else Token.WORD
    }

    private val verdictGiven: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val attempts = ConcurrentHashMap<String, AtomicInteger>()

    /** True while this APK path has no verdict yet and has attempts left. The caller has already judged the rest (no binder after a launch, not a call). */
    fun isDue(apk: String): Boolean = apk !in verdictGiven && (attempts[apk]?.get() ?: 0) < MAX_ATTEMPTS

    /** Takes one attempt for [apk]; false when it already has a verdict or has used them all. */
    @Synchronized
    fun beginAttempt(apk: String): Boolean {
        if (!isDue(apk)) return false
        attempts.getOrPut(apk) { AtomicInteger(0) }.incrementAndGet()
        return true
    }

    /** The check reached a verdict for [apk]: it is not due again in this process. */
    fun noteVerdict(apk: String) { verdictGiven.add(apk) }

    /** Test hook and [com.baba.callvault.testing.SharedStateReset]. */
    internal fun forgetForTest() { verdictGiven.clear(); attempts.clear(); callSkipSaid = false }

    /** The line this verdict is told as. */
    fun line(v: Verdict): SafeLine = when {
        v.result == Result.OK -> SafeLine.of(RecorderLines.SC_OK)
        v.shape.isEmpty() -> SafeLine.of(RecorderLines.SC_FAILED_PLAIN, Arg.code(v.result))
        else -> SafeLine.of(RecorderLines.SC_FAILED, Arg.code(v.result), Arg.list(v.shape.map { Arg.code(it) }, ListSep.SPACE))
    }

    @Volatile private var callSkipSaid = false

    /**
     * Runs the check over the embedded shell, bounded, and says the verdict through [tell]. Call it with NO lock held. A connection that is not
     * live is not opened for this: told as not run. Returns the verdict, or null when it did not run; only a verdict ends the path ([noteVerdict]).
     *
     * [mayRun] answers "may this check go on right now?", false while a call is up or a call took part in the launch (G06-D r2 M1). It is asked
     * BEFORE anything is opened (a skip uses no attempt and holds no ADB connection), while the output is read, and once more at the end: a check
     * that ends silent or cut short while a call wants the recorder is not a verdict (the call's own launch can end the check's process, and a
     * NO_OUTPUT or TIMED_OUT told then would say the build does not start). A conclusive answer (the OK marker, a missing class) stands. The
     * check holds the ADB connection only while its shell opens (bounded by [READ_CAP_MS]); it never takes the heavy ADB lock.
     */
    fun run(context: Context, apk: String, mayRun: () -> Boolean = { true }, tell: (SafeLine) -> Unit): Verdict? {
        if (!mayRun()) {
            if (!callSkipSaid) {
                callSkipSaid = true
                tell(SafeLine.of(RecorderLines.SC_NOT_RUN, Arg.line(SafeLine.of(RecorderLines.SC_WHY_CALL))))
            }
            return null
        }
        if (!beginAttempt(apk)) return null
        if (!AdbShell.hasLiveConnection(context)) {
            tell(SafeLine.of(RecorderLines.SC_NOT_RUN, Arg.line(SafeLine.of(RecorderLines.SC_WHY_NO_CONNECTION))))
            return null
        }
        val sink = StringBuffer()
        val result = BoundedCall.runWithResource(
            BoundedName.SELF_CHECK, READ_CAP_MS, log = { SetupLog.w(SetupTag.RECORDER_LAUNCHER, it) },
            open = { AdbShell.openShell(context, command(apk)) },
        ) { shell -> ShellOutputRead.readInto(shell.openInputStream(), sink) { it.contains(OK_MARKER) || !mayRun() }; true }
        val verdict = when (result) {
            is BoundedResult.Done, BoundedResult.NoValue -> classify(sink.toString(), timedOut = false)
            BoundedResult.TimedOut -> classify(sink.toString(), timedOut = true)
            // Busy (an earlier check still running) or a throw is UNKNOWN: told as not run, never as a verdict.
            BoundedResult.Busy, is BoundedResult.Threw -> {
                tell(SafeLine.of(RecorderLines.SC_NOT_RUN, Arg.line(SafeLine.of(RecorderLines.SC_WHY_UNKNOWN))))
                return null
            }
        }
        val silent = verdict.result == Result.NO_OUTPUT || verdict.result == Result.TIMED_OUT
        if (silent && !mayRun()) {
            tell(SafeLine.of(RecorderLines.SC_NOT_RUN, Arg.line(SafeLine.of(RecorderLines.SC_WHY_CALL))))
            return null
        }
        noteVerdict(apk)
        tell(line(verdict))
        return verdict
    }
}
