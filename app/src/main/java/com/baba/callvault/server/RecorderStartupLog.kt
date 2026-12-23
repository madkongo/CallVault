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
import java.io.File
import java.io.FileOutputStream

/**
 * W3-G06 §5.3 (a) (G06-D, BabApps #277): a recorder that dies while it starts leaves a trace the next one can report.
 *
 * The recorder's main installs an uncaught-exception handler FIRST; the handler (and the existing catch in main) writes one line to a ring file
 * of at most [MAX_BYTES], `/data/local/tmp/cv_recorder_startup_<uid>` (a per-uid name, so a shell host and a root host never share one).
 * One record per line: `v1;epoch;bootId;pid;stage;class;frames=<n>;ours=<up to 4 of our frames>;first=<first framework frame>`. It never holds a
 * message (a message can hold a path, a number or a name).
 *
 * The line is written and flushed before anything else; the disk sync runs on the shared bounded worker (BoundedCall) for at most
 * [SYNC_JOIN_MS], so a dying process never hangs on storage (a sync that does not finish is left behind and the handler returns).
 *
 * The app reads the file through `diagnosticDump(`[DUMP_KEY]`)` and parses it with [parse]: a line that does not parse is an
 * [Parsed.Unparsed] entry, never skipped silently and never moved past (a torn last line).
 */
internal object RecorderStartupLog {
    const val DUMP_KEY = "recorder_startup"
    const val MAX_BYTES = 16 * 1024
    const val SYNC_JOIN_MS = 200L
    private const val VERSION = "v1"
    private const val OURS_MAX = 4
    private const val OUR_PREFIX = "com.baba.callvault."
    private const val MIN_FIELDS = 8

    /** What the dump answers when the ring could not be written in this process. */
    const val UNWRITABLE = "unwritable"

    /** What the dump answers when no record has ever been written. */
    const val NONE = "none"

    /**
     * Where the start-up was. [SECRET] and [ARGS] are exits that are not exceptions (the launch secret is missing; no arguments came), so
     * they have no exception class and no frames: they are written by [recordStage].
     */
    enum class Stage(val word: String) { MAIN("main"), DELIVERY("delivery"), UNCAUGHT("uncaught"), SECRET("secret"), ARGS("args");
        companion object { fun of(word: String): Stage? = entries.firstOrNull { it.word == word } }
    }

    data class Record(
        val epochMs: Long,
        val bootId: String,
        val pid: Int,
        val stage: Stage,
        val cls: String,
        val frames: Int,
        val ours: List<String>,
        val first: String,
    )

    sealed class Parsed {
        data class Good(val record: Record) : Parsed()
        data class Unparsed(val bytes: Int) : Parsed()
    }

    fun pathFor(uid: Int): String = "/data/local/tmp/cv_recorder_startup_$uid"

    private fun clean(s: String): String = buildString {
        for (c in s) append(if (c == ';' || c == '|' || c == '=' || c == '\n' || c == '\r') '_' else c)
    }

    /** The skeleton of [t]: counts and names of code only, never its message. */
    fun recordOf(t: Throwable, stage: Stage, epochMs: Long, bootId: String, pid: Int): Record {
        val frames = t.stackTrace
        val ours = frames.filter { it.className.startsWith(OUR_PREFIX) }.take(OURS_MAX)
            .map { it.className.removePrefix(OUR_PREFIX) + "." + it.methodName }
        val first = frames.firstOrNull { !it.className.startsWith(OUR_PREFIX) }?.let { it.className + "." + it.methodName }.orEmpty()
        return Record(epochMs, bootId, pid, stage, t.javaClass.name, frames.size, ours, first)
    }

    fun format(r: Record): String =
        listOf(
            VERSION, r.epochMs.toString(), clean(r.bootId), r.pid.toString(), r.stage.word, clean(r.cls),
            "frames=${r.frames}", "ours=" + r.ours.joinToString("|") { clean(it) }, "first=" + clean(r.first),
        ).joinToString(";")

    /** One line, or [Parsed.Unparsed] when it is not a whole `v1` record (the whole line length is the cost told). */
    fun parseLine(line: String): Parsed {
        val bad = Parsed.Unparsed(line.length)
        val f = line.split(';')
        if (f.size < MIN_FIELDS + 1 || f[0] != VERSION) return bad
        val epoch = f[1].toLongOrNull() ?: return bad
        val pid = f[3].toIntOrNull() ?: return bad
        val stage = Stage.of(f[4]) ?: return bad
        val frames = f[6].removePrefix("frames=").takeIf { f[6].startsWith("frames=") }?.toIntOrNull() ?: return bad
        if (!f[7].startsWith("ours=") || !f[8].startsWith("first=")) return bad
        val ours = f[7].removePrefix("ours=").split('|').filter { it.isNotEmpty() }
        return Parsed.Good(Record(epoch, f[2], pid, stage, f[5], frames, ours, f[8].removePrefix("first=")))
    }

    fun parse(text: String): List<Parsed> = text.lines().filter { it.isNotBlank() }.map { parseLine(it) }

    /** What the write did. */
    enum class Write { WRITTEN, UNWRITABLE, SKIPPED }

    @Volatile
    private var lastWrite: Write? = null

    /**
     * Appends [line] to [file] and flushes it; the ring keeps whole lines and at most [MAX_BYTES] (the oldest lines go first). The disk sync is
     * [sync], run on the bounded worker for at most [SYNC_JOIN_MS].
     *
     * A sync that fails or does not finish is silent by design (G06-D r2 L5): the recorder that writes here is dying and has no channel to say
     * so. The write itself already happened and was flushed before the sync, so the line is in the kernel either way; only a power loss in
     * the next moments could lose it.
     */
    fun append(file: File, line: String, sync: (FileOutputStream) -> Unit = { it.fd.sync() }): Write {
        val result = try {
            val text = line + "\n"
            val old = runCatching { file.readText() }.getOrDefault("") // absent or unreadable: a ring with no older lines
            val fits = old.length + text.length <= MAX_BYTES
            // Fits: a plain append (a crash mid-write never loses the older lines). Full: the ring is rewritten without its oldest lines.
            val payload = if (fits) text else trimToFit(old, MAX_BYTES - text.length) + text
            FileOutputStream(file, fits).use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()
                // Bounded by the shared worker (BoundedCall): a sync that does not finish is left behind and the handler returns.
                BoundedCall.run(BoundedName.STARTUP_SYNC, SYNC_JOIN_MS) { sync(out); true }
            }
            Write.WRITTEN
        } catch (e: java.io.IOException) {
            Write.UNWRITABLE
        } catch (e: SecurityException) {
            Write.UNWRITABLE
        }
        lastWrite = result
        return result
    }

    /** The tail of [old], whole lines only, of at most [room] characters. */
    internal fun trimToFit(old: String, room: Int): String {
        if (room <= 0) return ""
        val lines = old.lines().filter { it.isNotEmpty() }
        var total = 0
        val kept = ArrayDeque<String>()
        for (l in lines.asReversed()) {
            if (total + l.length + 1 > room) break
            kept.addFirst(l)
            total += l.length + 1
        }
        return kept.joinToString("") { it + "\n" }
    }

    /** Test hook and the shared reset: this process has written nothing. */
    internal fun forgetForTest() { lastWrite = null; started = false; RecorderCrashLog.forgetForTest() }

    /** What the dump answers: the ring's text, [NONE], or [UNWRITABLE] when this process failed to write one and there is none. */
    fun dump(file: File): String {
        val text = runCatching { file.readText().takeLast(MAX_BYTES) }.getOrNull()
        return when {
            !text.isNullOrEmpty() -> text
            lastWrite == Write.UNWRITABLE -> UNWRITABLE
            else -> NONE
        }
    }

    private fun bootId(): String = runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim() }.getOrDefault("")

    /**
     * Installed FIRST in the recorder's main (after the `--selfcheck` branch): an uncaught exception is written, then the previous handler runs.
     */
    fun install(uid: Int, pid: Int, file: File = File(pathFor(uid)), crashFile: File = File(RecorderCrashLog.pathFor(uid))) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            runCatching { recordFailure(Stage.UNCAUGHT, t, uid, pid, file, crashFile) }
            previous?.uncaughtException(thread, t)
        }
    }

    /**
     * Writes one record for [t] (also called by main's own catch). Never throws. Once [markStarted] ran this is a no-op that answers
     * [Write.WRITTEN]'s opposite, [Write.SKIPPED]: the ring is a START-UP ring, so a crash after the start (a recording thread, a
     * binder call) is not told as "failed while it started". It goes to a file of its own instead ([RecorderCrashLog], BabApps #701).
     */
    fun recordFailure(
        stage: Stage, t: Throwable, uid: Int, pid: Int, file: File = File(pathFor(uid)), crashFile: File = File(RecorderCrashLog.pathFor(uid)),
    ): Write = runCatching {
        if (started) { RecorderCrashLog.record(t, bootId(), uid, pid, crashFile); return@runCatching Write.SKIPPED }
        append(file, format(recordOf(t, stage, System.currentTimeMillis(), bootId(), pid)))
    }.getOrDefault(Write.UNWRITABLE)

    /**
     * Writes one record for a start-up exit that throws nothing (the missing secret, the empty arguments): the stage only, no class, no frames.
     * Never throws; silent once [markStarted] ran, like [recordFailure].
     */
    fun recordStage(stage: Stage, uid: Int, pid: Int, file: File = File(pathFor(uid))): Write = runCatching {
        if (started) return@runCatching Write.SKIPPED
        append(file, format(Record(System.currentTimeMillis(), bootId(), pid, stage, "", 0, emptyList(), "")))
    }.getOrDefault(Write.UNWRITABLE)

    /** The recorder finished starting (delivery done, about to loop): from here nothing is written to the start-up ring. */
    fun markStarted() { started = true }

    @Volatile private var started = false
}
