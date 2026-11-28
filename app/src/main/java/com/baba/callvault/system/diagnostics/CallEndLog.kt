/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.system.diagnostics

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallEndLines

/**
 * An always-on record of what happens to a recording at the end of a call, written whether or not debug
 * logging is on, into the same file as [com.baba.callvault.integrations.adb.TransportTimeline] (and so into
 * every debug report, under "USB debugging switched off (always on)").
 *
 * Why (BabApps item 69, GitHub #63): a 51-minute call was saved to the folder but never reached the library, and
 * with logging off nothing could say whether the catalog write ran, failed, or never started, whether the
 * duration probe stalled, or which capture path made the file. Logging only: nothing here changes what happens.
 *
 * No phone numbers and no contact names: a file name is cut down to its timestamp, direction marker and
 * extension by [safeName], and the whole line is then passed through [AppLogger.redactForReport].
 */
object CallEndLog {

    /** A list-row duration probe is only worth a line when it takes longer than this. */
    const val SLOW_ROW_PROBE_MS = 2_000L

    private val STAMP = Regex("""\d{8}_\d{6}\.\d{3}(?:[+-]|%2[Bb])\d{4}|(?<!\d)${com.baba.callvault.utils.FileNameStamp.PAIR_PATTERN}(?!\d)""")
    private val MARKER = Regex("""^_(?:in|out|import(?:_transcribeonly)?|voip(?:-[^_\s.]+)?)(?=[_.\s-]|%20)""")
    private val EXTENSION = Regex("""\.([A-Za-z0-9]{1,5})$""")

    /**
     * The recording's name with the person left out, as `stamp=<yyyyMMddHHmmssSSS>.<ext>` plus ` dir=<marker>` when the
     * name has a direction marker (`in`, `out`, `voip-App`, `import`). That is the one form the redactor protects
     * (G12-B0, brief correction 1): 17 ASCII digits, then the extension. A day+time name (#82) has no milliseconds, so
     * they print as `000`; its UTC offset is dropped. A name in a template with no timestamp becomes `?` plus the
     * extension. An extension outside the redactor's audio list (an imported `.mp4`) still prints, and the redactor
     * then hides the digits as an id: a lost stamp, never a leak.
     */
    fun safeName(name: String): String {
        val extension = EXTENSION.find(name)?.value.orEmpty()
        val stamp = STAMP.find(name) ?: return "?$extension"
        // `yyyyMMdd_HHmmss.SSS` then the offset, or a day+time pair; the offset is not part of the stamp.
        val raw = stamp.value
        val local = if (raw.length > LOCAL_STAMP_CHARS && raw[8] == '_' && raw[15] == '.') raw.substring(0, LOCAL_STAMP_CHARS) else raw
        val digits = local.filter { it in '0'..'9' }
        val marker = MARKER.find(name.substring(stamp.range.last + 1))?.value?.removePrefix("_")
        val padded = digits.padEnd(STAMP_DIGITS, '0').take(STAMP_DIGITS)
        return "stamp=$padded$extension" + (marker?.let { " dir=$it" } ?: "")
    }

    private const val STAMP_DIGITS = 17
    private const val LOCAL_STAMP_CHARS = 19

    /**
     * How a failure reads in an always-on line (G12-B round 3, review G R2-M2), never with its message, which holds
     * paths, file names and through them contacts:
     * - an I/O, SAF or permission failure (an IOException or SecurityException in its chain): the class and the errno it
     *   carries ([failureClass]);
     * - anything else: the class and OUR first stack frame, `Class.method:line` (where in CallVault it failed);
     * - a LinkageError or ClassNotFoundException also names what was missing, only when it is a platform, library or our
     *   own class (`android.`, `androidx.`, `java.`, `javax.`, `kotlin.`, `kotlinx.`, `dalvik.`, `com.google.`,
     *   `com.baba.`), else `[name]`.
     */
    fun describe(failure: Throwable): String {
        val cls = failure.javaClass.simpleName
        if (causes(failure).any { it is java.io.IOException || it is SecurityException }) return failureClass(failure)
        val parts = listOfNotNull(missingName(failure), ourFrame(failure)?.let { "at $it" })
        return if (parts.isEmpty()) cls else "$cls (${parts.joinToString(", ")})"
    }

    private fun causes(t: Throwable): Sequence<Throwable> = generateSequence(t) { it.cause }.take(MAX_CAUSES)

    /** The first frame in our own code, in the failure or its causes: `Class.method:line`. */
    internal fun ourFrame(failure: Throwable): String? = causes(failure).flatMap { it.stackTrace.asSequence() }
        .firstOrNull { it.className.startsWith(OUR_CODE) }
        ?.let { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }

    /**
     * The missing class or member of a linkage failure, read from the message's known SHAPES only (round 4, R3-L1 / S-L6):
     * `No virtual|static|direct|interface method m(…) in class Lpkg/Cls;` → `pkg.Cls.m`; `Didn't find class "pkg.Cls"` →
     * that name; `Failed resolution of: Lpkg/Cls;` → `pkg.Cls`; a bare class name as the whole message. Only a name under
     * a known prefix is printed; anything else, or any other shape, is `[name]`.
     */
    private fun missingName(failure: Throwable): String? {
        if (failure !is LinkageError && failure !is ClassNotFoundException) return null
        val msg = failure.message ?: return null
        val name = NO_METHOD.find(msg)?.let { "${it.groupValues[2].replace('/', '.')}.${it.groupValues[1]}" }
            ?: DIDNT_FIND.find(msg)?.groupValues?.get(1)
            ?: RESOLUTION.find(msg)?.groupValues?.get(1)?.replace('/', '.')
            ?: msg.trim().takeIf { BARE_CLASS.matches(it) }
        return name?.takeIf { KNOWN_PREFIX.matches(it) } ?: "[name]"
    }

    private val NO_METHOD = Regex("""^No (?:virtual|static|direct|interface|super) method (\w+)\([^)]*\)\S* in class L([\w/$]+);""")
    private val DIDNT_FIND = Regex("""^Didn't find class "([\w.$]+)"""")
    private val RESOLUTION = Regex("""^Failed resolution of: L([\w/$]+);""")
    private val BARE_CLASS = Regex("""[\w.$]+""")
    private val KNOWN_PREFIX = Regex("""^(?:android|androidx|java|javax|kotlin|kotlinx|dalvik|com\.google|com\.baba)\.[\w.$]+$""")

    private const val OUR_CODE = "com.baba."


    /**
     * `IOException (errno 28 ENOSPC)`: the class, and the first errno name found in the failure's chain from a fixed set
     * (round 2, review L2: a class alone no longer told a full disk from a lost grant or a network error). Only the
     * errno name is read from a message, never anything else of it.
     */
    fun failureClass(failure: Throwable): String {
        var t: Throwable? = failure
        var depth = 0
        while (t != null && depth < MAX_CAUSES) {
            t.message?.let { msg -> ERRNO_NAME.find(msg)?.value?.let { name -> ERRNO[name]?.let { return "${failure.javaClass.simpleName} (errno $it $name)" } } }
            t = t.cause
            depth++
        }
        return failure.javaClass.simpleName
    }

    private const val MAX_CAUSES = 4
    private val ERRNO_NAME = Regex("""\bE[A-Z]{2,14}\b""")

    /** Linux errno values of the names a storage, Drive or network failure carries. */
    private val ERRNO = mapOf(
        "EPERM" to 1, "ENOENT" to 2, "EIO" to 5, "EBADF" to 9, "EAGAIN" to 11, "ENOMEM" to 12, "EACCES" to 13, "EBUSY" to 16,
        "EEXIST" to 17, "ENOTDIR" to 20, "EISDIR" to 21, "EINVAL" to 22, "EMFILE" to 24, "ENOSPC" to 28, "EROFS" to 30,
        "EPIPE" to 32, "ENAMETOOLONG" to 36, "ENOTEMPTY" to 39, "ENETUNREACH" to 101, "ECONNRESET" to 104, "ENOTCONN" to 107,
        "ETIMEDOUT" to 110, "ECONNREFUSED" to 111, "EHOSTUNREACH" to 113, "EDQUOT" to 122,
    )

    /** The end-of-call catalog write is about to start. */
    fun catalogStart(name: String, sizeBytes: Long): String =
        "catalog write start: ${safeName(name)} size=$sizeBytes"

    /** The end-of-call catalog write finished: [failure] null means the row was written. */
    fun catalogEnd(name: String, sizeBytes: Long, elapsedMs: Long, failure: Throwable?): String =
        if (failure == null) "catalog write done: ${safeName(name)} size=$sizeBytes elapsed=${elapsedMs}ms"
        else "catalog write FAILED: ${safeName(name)} size=$sizeBytes elapsed=${elapsedMs}ms ${describe(failure)}"

    /** The end-of-call duration probe is about to start (only runs when a minimum duration is set). */
    fun probeStart(path: String, name: String): String =
        "end-of-call duration probe start ($path): ${safeName(name)}"

    /** The end-of-call duration probe ended. A result of 0 means the container declared no duration, or the read failed. */
    fun probeEnd(path: String, name: String, elapsedMs: Long, durationMs: Long): String =
        "end-of-call duration probe end ($path): ${safeName(name)} elapsed=${elapsedMs}ms result=${durationMs}ms"

    /** The capture path a call is using. */
    fun capturePath(path: String, mode: String, source: String, codec: String): String =
        "capture path: $path mode=$mode source=$source codec=$codec"

    /** A list-row duration probe that took long; null when it was not slow enough to be worth a line. */
    fun slowRowProbe(name: String, fileBytes: Long, elapsedMs: Long, durationMs: Long): String? =
        if (elapsedMs <= SLOW_ROW_PROBE_MS) null
        else "slow list duration probe: ${safeName(name)} length=$fileBytes elapsed=${elapsedMs}ms result=${durationMs}ms"

    /**
     * The capture path's name, from the flags the engine already keeps. [expectsDirect] is what the app
     * expects of the daemon: it falls back to scrcpy when the direct path cannot start, and the daemon's own
     * log never reaches this process, so this says what was asked for.
     */
    fun capturePathName(appCallMix: Boolean, handoff: Boolean, daemon: Boolean, expectsDirect: Boolean): String = when {
        appCallMix -> "app-call mix (daemon)"
        handoff -> "handoff (resilient)"
        daemon && expectsDirect -> "daemon direct AudioRecord"
        daemon -> "daemon scrcpy (muxer)"
        else -> "local scrcpy over ADB (muxer)"
    }

    /**
     * A call that could not start, with the cause (GH #89): the failure's class and message, whether the recorder
     * was connected, and what `init.svc.adbd` said. Without this a start that failed with logging off left nothing.
     */
    fun startFailed(failure: Throwable, recorderConnected: Boolean, adbd: String): String =
        "call start FAILED: ${describe(failure)} recorderConnected=$recorderConnected adbd=$adbd"

    /** [line] with its line breaks turned into spaces: the always-on file holds one entry per line. */
    fun singleLine(line: String): String = line.replace(LINE_BREAKS, " ")

    private val LINE_BREAKS = Regex("[\\r\\n]+")

    /**
     * Writes [line] to the always-on file and to the ordinary log, as one line. Never throws. On the main thread the file write
     * is posted to `cv-always-on` with this moment's time ([AlwaysOnWriter], G12-A1), so a call's start never waits on a file.
     */
    @LegacyAlwaysOnLine
    fun record(context: Context, line: String) {
        write(context, line, System.currentTimeMillis())
    }

    /**
     * A call decision or outcome (G12-A1, design §2.1-§2.3): written like [record] to the shared file AND to the decisions file
     * ([CallDecisionJournal]), which the report prints first. One decision line and one outcome line per call.
     */
    @LegacyAlwaysOnLine
    fun decision(context: Context, line: String) {
        // One event time for both files. The decisions file is written here, with this function's own parameter, so the
        // always-on scan reads every caller's argument (round 2 L4).
        val at = System.currentTimeMillis()
        write(context, line, at)
        runCatching { CallDecisionJournal.record(context, line, at) }
    }

    private fun write(context: Context, line: String, at: Long) {
        runCatching {
            // The sink cleans the line once; AppLogger redacts its own copy.
            val safe = singleLine(line)
            UsbDebuggingEvents.record(context, "call: $safe", at)
            AppLogger.i(TAG, safe)
        }
    }

    /**
     * Writes [line] to the always-on file and to the ordinary log, as one line (BabApps #484, F0b). Never throws. On the main
     * thread the file write is posted to `cv-always-on` with this moment's time, so a call's start never waits on a file.
     */
    fun record(context: Context, line: SafeLine) {
        write(context, line, System.currentTimeMillis())
    }

    /** A call decision or outcome as a [SafeLine]: the shared file and the decisions file, with one event time. */
    fun decision(context: Context, line: SafeLine) {
        val at = System.currentTimeMillis()
        write(context, line, at)
        runCatching { CallDecisionJournal.record(context, line, at) }
    }

    private fun write(context: Context, line: SafeLine, at: Long) {
        runCatching {
            UsbDebuggingEvents.record(context, SafeLine.of(CallEndLines.CALL_LINE, Arg.line(line)), at)
            // Built where it is written (cv-always-on from the main thread), never by this caller (design §3.1).
            // The ordinary log keeps its copy, written by the same writer.
            AlwaysOnWriter.post(at, { _, text -> AppLogger.i(TAG, singleLine(text)) }, line)
        }
    }

    /** The end-of-call duration probe is about to start; [path] names the capture path (an enum of ours through [Arg.code]). */
    fun probeStart(path: Arg, name: String): SafeLine = SafeLine.of(CallEndLines.PROBE_START, path, Arg.recording(name))

    /** The end-of-call duration probe ended. A result of 0 means the container declared no duration, or the read failed. */
    fun probeEnd(path: Arg, name: String, elapsedMs: Long, durationMs: Long): SafeLine =
        SafeLine.of(CallEndLines.PROBE_END, path, Arg.recording(name), Arg.ms(elapsedMs), Arg.ms(durationMs))

    /** [timedProbe] as a [SafeLine]: the recording's name goes through [Arg.recording] inside, so it can never print a person. */
    inline fun timedProbe(context: Context, path: Arg, name: String, block: () -> Long): Long {
        record(context, probeStart(path, name))
        val t0 = SystemClock.elapsedRealtime()
        val result = block()
        record(context, probeEnd(path, name, SystemClock.elapsedRealtime() - t0, result))
        return result
    }

    /** Runs [block], the end-of-call duration probe, with a start and an end line around it. */
    @LegacyAlwaysOnLine
    inline fun timedProbe(context: Context, path: String, name: String, block: () -> Long): Long {
        record(context, probeStart(path, name))
        val t0 = SystemClock.elapsedRealtime()
        val result = block()
        record(context, probeEnd(path, name, SystemClock.elapsedRealtime() - t0, result))
        return result
    }

    const val TAG = "CV:CallEnd"
}
