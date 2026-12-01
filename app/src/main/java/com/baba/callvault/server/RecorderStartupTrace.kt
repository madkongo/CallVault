/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines

/**
 * W3-G06 §5.3 (a) (G06-D, BabApps #277), the app's half: on a fresh recorder binder, read what an EARLIER start of this uid's recorder wrote when it died
 * while starting ([RecorderStartupLog]) and say it once, always on.
 *
 * - **Watermark** ([Mark], `epoch;pid` of the last parsable line said): a line already said is never said again. A torn line
 *   (does not parse, is not `v1;`, has too few fields) is told as `unparsed (<n> bytes)` and NEVER moves the watermark; the next parsable
 *   newer line does. A torn line is told once per size, not at every binder.
 * - An old recorder answers null: one `not available` line per process.
 * - A read that did not answer (timed out, busy, threw) is UNKNOWN: told, and tried again at the next fresh binder.
 * - The read runs on its own thread, so nothing waits for it, least of all a call's start.
 */
internal object RecorderStartupTrace {
    private const val READ_CAP_MS = 1_000L

    data class Mark(val epochMs: Long, val pid: Int)

    /** What one dump answer leads to: the lines to say and the state to keep. */
    data class Verdict(val lines: List<SafeLine>, val mark: Mark?, val unparsedSaidBytes: Int, val unwritableSaid: Boolean)

    /** The failure class as a closed word (a class name is not a free string in a line). */
    enum class FailureClass(val fullName: String?) {
        OUT_OF_MEMORY("java.lang.OutOfMemoryError"),
        SECURITY("java.lang.SecurityException"),
        NULL_POINTER("java.lang.NullPointerException"),
        ILLEGAL_STATE("java.lang.IllegalStateException"),
        ILLEGAL_ARGUMENT("java.lang.IllegalArgumentException"),
        CLASS_NOT_FOUND("java.lang.ClassNotFoundException"),
        NO_CLASS_DEF("java.lang.NoClassDefFoundError"),
        LINKAGE("java.lang.LinkageError"),
        NO_SUCH_METHOD("java.lang.NoSuchMethodError"),
        REMOTE("android.os.RemoteException"),
        NOT_MAPPED(null);

        companion object {
            fun of(name: String): FailureClass = entries.firstOrNull { it.fullName == name } ?: NOT_MAPPED
        }
    }

    /** Who owns the first non-CallVault frame: a closed word for the framework package it sits in (the full frame stays in the ring file). */
    enum class FrameOwner(val prefix: String?) {
        NONE(null),
        ANDROID_OS("android.os."),
        ANDROID_APP("android.app."),
        ANDROID_CONTENT("android.content."),
        ANDROID_SYSTEM("android.system."),
        ANDROID_MEDIA("android.media."),
        JAVA("java."),
        LIBCORE("libcore."),
        COM_ANDROID("com.android."),
        DALVIK("dalvik."),
        NOT_MAPPED(null);

        companion object {
            fun of(frame: String): FrameOwner =
                if (frame.isEmpty()) NONE else entries.firstOrNull { it.prefix != null && frame.startsWith(it.prefix) } ?: NOT_MAPPED
        }
    }

    /** Pure: [text] is the dump's answer (null or blank from an old recorder). [unavailableSaid] is the process's one-shot memory. */
    fun decide(text: String?, mark: Mark?, unparsedSaidBytes: Int, unwritableSaid: Boolean, unavailableSaid: Boolean): Pair<Verdict, Boolean> {
        val keep = Verdict(emptyList(), mark, unparsedSaidBytes, unwritableSaid)
        if (text.isNullOrBlank()) {
            if (unavailableSaid) return keep to true
            return keep.copy(lines = listOf(SafeLine.of(RecorderLines.ST_UNAVAILABLE))) to true
        }
        val body = text.trim()
        if (body == RecorderStartupLog.NONE) return keep to unavailableSaid
        if (body == RecorderStartupLog.UNWRITABLE) {
            if (unwritableSaid) return keep to unavailableSaid
            return keep.copy(lines = listOf(SafeLine.of(RecorderLines.ST_UNWRITABLE)), unwritableSaid = true) to unavailableSaid
        }
        val entries = RecorderStartupLog.parse(body)
        val seenAt = mark?.let { m -> entries.indexOfLast { it is RecorderStartupLog.Parsed.Good && it.record.epochMs == m.epochMs && it.record.pid == m.pid } } ?: -1
        val newer = entries.drop(seenAt + 1)
        val good = newer.filterIsInstance<RecorderStartupLog.Parsed.Good>()
        val torn = newer.filterIsInstance<RecorderStartupLog.Parsed.Unparsed>().sumOf { it.bytes }
        val lines = ArrayList<SafeLine>()
        var newMark = mark
        if (good.isNotEmpty()) {
            val last = good.last().record
            lines.add(failureLine(last, older = good.size - 1))
            newMark = Mark(last.epochMs, last.pid)
        }
        var tornSaid = unparsedSaidBytes
        // A torn line after the newest good one (or with none): told, once per size. It never moves the watermark.
        if (torn > 0 && torn != unparsedSaidBytes) {
            lines.add(SafeLine.of(RecorderLines.ST_UNPARSED, Arg.bytes(torn.toLong())))
            tornSaid = torn
        }
        return Verdict(lines, newMark, tornSaid, unwritableSaid) to unavailableSaid
    }

    private fun failureLine(r: RecorderStartupLog.Record, older: Int): SafeLine = SafeLine.of(
        RecorderLines.ST_FAILED,
        Arg.code(r.stage),
        Arg.code(FailureClass.of(r.cls)),
        Arg.count(r.frames),
        Arg.count(r.ours.size),
        Arg.code(FrameOwner.of(r.first)),
        Arg.count(older),
    )

    @Volatile private var mark: Mark? = null
    @Volatile private var unparsedSaidBytes = 0
    @Volatile private var unwritableSaid = false
    @Volatile private var unavailableSaid = false
    @Volatile private var readFor: Any? = null

    /** Reads once per recorder binder, on its own thread, and says what it found through [tell]; a read that did not answer is tried again at the next fresh binder. */
    fun readOnce(service: IRecorderService?, tell: (SafeLine) -> Unit) {
        val binder = service?.asBinder() ?: return
        synchronized(this) {
            if (readFor === binder) return
            readFor = binder
        }
        val worker = Thread {
            val answer = BoundedCall.run(BoundedName.STARTUP_READ, READ_CAP_MS, log = { SetupLog.w(SetupTag.RECORDER_BACKEND, it) }) {
                service.diagnosticDump(RecorderStartupLog.DUMP_KEY, null).orEmpty()
            }
            apply(answer, binder, tell)
        }.apply { isDaemon = true; name = BoundedName.STARTUP_READ.key }
        runCatching { worker.start() }.onFailure { synchronized(this) { if (readFor === binder) readFor = null } }
    }

    private fun apply(answer: BoundedResult<String>, binder: Any, tell: (SafeLine) -> Unit) {
        val unanswered = StaleClearLine.unansweredLine(answer)
        if (unanswered != null) {
            synchronized(this) { if (readFor === binder) readFor = null }
            runCatching { tell(SafeLine.of(RecorderLines.ST_NO_ANSWER, Arg.line(unanswered))) }
            return
        }
        val lines = synchronized(this) {
            val (v, unavail) = decide((answer as BoundedResult.Done).value, mark, unparsedSaidBytes, unwritableSaid, unavailableSaid)
            mark = v.mark
            unparsedSaidBytes = v.unparsedSaidBytes
            unwritableSaid = v.unwritableSaid
            unavailableSaid = unavail
            v.lines
        }
        lines.forEach { line -> runCatching { tell(line) } }
    }

    /** Test hook and [com.baba.callvault.testing.SharedStateReset]: this process starts again. */
    @Synchronized
    internal fun forgetForTest() {
        mark = null
        unparsedSaidBytes = 0
        unwritableSaid = false
        unavailableSaid = false
        readFor = null
    }
}
