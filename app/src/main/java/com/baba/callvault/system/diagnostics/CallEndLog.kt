/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.system.diagnostics

import com.baba.callvault.integrations.adb.AdbdState
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.utils.safelog.FailureText
import com.baba.callvault.utils.safelog.RecordingName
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

    /**
     * The recording's name with the person left out (see [RecordingName.safeName]): `stamp=<17 digits>.<ext>` plus ` dir=<marker>`.
     * A delegate until F-end (design W3-G12B2 §1.3); [Arg.recording] is the form a typed line uses.
     */
    fun safeName(name: String): String = RecordingName.safeName(name)

    /** How a failure reads in an always-on line, never with its message (see [FailureText.describe]). A delegate until F-end. */
    fun describe(failure: Throwable): String = FailureText.describe(failure)

    /** `IOException (errno 28 ENOSPC)`: the class and the errno name found in the chain (see [FailureText.failureClass]). A delegate until F-end. */
    fun failureClass(failure: Throwable): String = FailureText.failureClass(failure)

    /** The end-of-call catalog write is about to start. */
    fun catalogStart(name: String, sizeBytes: Long): SafeLine =
        SafeLine.of(CallEndLines.CATALOG_START, Arg.recording(name), Arg.bytes(sizeBytes))

    /** The end-of-call catalog write finished: [failure] null means the row was written. */
    fun catalogEnd(name: String, sizeBytes: Long, elapsedMs: Long, failure: Throwable?): SafeLine =
        if (failure == null) SafeLine.of(CallEndLines.CATALOG_DONE, Arg.recording(name), Arg.bytes(sizeBytes), Arg.ms(elapsedMs))
        else SafeLine.of(CallEndLines.CATALOG_FAILED, Arg.recording(name), Arg.bytes(sizeBytes), Arg.ms(elapsedMs), Arg.failure(failure))

    /**
     * The capture path a call is using. The path, mode, source and codec are what the engine keeps as text; each is looked up in
     * its closed list here, so a value outside the list reads `?` (a path: `<path>`) and no caller text reaches the line.
     */
    fun capturePath(path: String, mode: String, source: String, codec: String): SafeLine = SafeLine.of(
        CallEndLines.CAPTURE_PATH,
        Arg.line(SafeLine.of(CAPTURE_PATHS[path] ?: CallEndLines.CAPTURE_PATH_OTHER)),
        closed(PrivilegedMode.entries.firstOrNull { it.name == mode }),
        if (source == SOURCE_VOIP) Arg.line(SafeLine.of(CallEndLines.SOURCE_VOIP))
        else closed(ScrcpyAudioSource.entries.firstOrNull { it.cliKey == source }),
        closed(ScrcpyAudioCodec.entries.firstOrNull { it.cliKey == codec }),
    )

    /** A VoIP call has no scrcpy source: the coordinator names it `voip` and the line prints it as before. */
    private const val SOURCE_VOIP = "voip"

    private fun closed(value: Enum<*>?): Arg = if (value != null) Arg.code(value) else Arg.line(SafeLine.of(CallEndLines.UNREAD_VALUE))

    /** A list-row duration probe that took long; null when it was not slow enough to be worth a line. */
    fun slowRowProbe(name: String, fileBytes: Long, elapsedMs: Long, durationMs: Long): SafeLine? =
        if (elapsedMs <= SLOW_ROW_PROBE_MS) null
        else SafeLine.of(CallEndLines.SLOW_ROW_PROBE, Arg.recording(name), Arg.bytes(fileBytes), Arg.ms(elapsedMs), Arg.ms(durationMs))

    /**
     * The capture path's name, from the flags the engine already keeps. [expectsDirect] is what the app
     * expects of the daemon: it falls back to scrcpy when the direct path cannot start, and the daemon's own
     * log never reaches this process, so this says what was asked for.
     */
    fun capturePathName(appCallMix: Boolean, handoff: Boolean, daemon: Boolean, expectsDirect: Boolean): String = when {
        appCallMix -> PATH_APP_CALL_MIX
        handoff -> PATH_HANDOFF
        daemon && expectsDirect -> PATH_DAEMON_DIRECT
        daemon -> PATH_DAEMON_SCRCPY
        else -> PATH_LOCAL_SCRCPY
    }

    private const val PATH_APP_CALL_MIX = "app-call mix (daemon)"
    private const val PATH_HANDOFF = "handoff (resilient)"
    private const val PATH_DAEMON_DIRECT = "daemon direct AudioRecord"
    private const val PATH_DAEMON_SCRCPY = "daemon scrcpy (muxer)"
    private const val PATH_LOCAL_SCRCPY = "local scrcpy over ADB (muxer)"
    private const val PATH_VOIP_DAEMON = "VoIP (daemon startVoipRecording)"

    /** Each capture path the engine names, with the template that prints it. */
    private val CAPTURE_PATHS = mapOf(
        PATH_APP_CALL_MIX to CallEndLines.CAPTURE_PATH_APP_CALL_MIX,
        PATH_HANDOFF to CallEndLines.CAPTURE_PATH_HANDOFF,
        PATH_DAEMON_DIRECT to CallEndLines.CAPTURE_PATH_DAEMON_DIRECT,
        PATH_DAEMON_SCRCPY to CallEndLines.CAPTURE_PATH_DAEMON_SCRCPY,
        PATH_LOCAL_SCRCPY to CallEndLines.CAPTURE_PATH_LOCAL_SCRCPY,
        PATH_VOIP_DAEMON to CallEndLines.CAPTURE_PATH_VOIP_DAEMON,
    )

    /**
     * A call that could not start, with the cause (GH #89): the failure's class and place (never its message), whether the
     * recorder was connected, and what `init.svc.adbd` said ([adbd] is an [AdbdState] name; anything else reads UNKNOWN).
     * Without this a start that failed with logging off left nothing.
     */
    fun startFailed(failure: Throwable, recorderConnected: Boolean, adbd: String): SafeLine = SafeLine.of(
        CallEndLines.START_FAILED, Arg.failure(failure), Arg.flag(recorderConnected),
        Arg.code(AdbdState.entries.firstOrNull { it.name == adbd } ?: AdbdState.UNKNOWN),
    )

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

    /** Runs [block], the end-of-call duration probe, with a start and an end line around it. A path that is neither carrier nor VoIP has no probe: [block] just runs. */
    @LegacyAlwaysOnLine
    inline fun timedProbe(context: Context, path: String, name: String, block: () -> Long): Long {
        val known = ProbePath.of(path) ?: return block()
        return timedProbe(context, Arg.code(known), name, block)
    }

    const val TAG = "CV:CallEnd"
}

/**
 * The capture path of an end-of-call duration probe, printed as its name. The constants are named as the line prints them, so the
 * line keeps its bytes. A closed set (#484 R2): there is no "other" (a path that is neither carrier nor VoIP has no probe).
 */
@Suppress("EnumEntryName")
enum class ProbePath {
    carrier, VoIP;

    companion object {
        /** The path named [path] (as the line prints it), or null when it is none of the two. */
        fun of(path: String): ProbePath? = entries.firstOrNull { it.name == path }
    }
}
