/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.content.Context
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import com.baba.callvault.utils.safelog.SafeLine
import java.io.File
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One capped always-on file in `filesDir`, written through [AlwaysOnWriter] (G12-A1, design §2.1): the shared
 * `usb_debugging_events.txt` ([com.baba.callvault.integrations.adb.UsbDebuggingEvents]) and `call_decisions.txt`
 * ([CallDecisionJournal]). The mechanics only; each owner decides what it writes.
 *
 * - A line carries the caller's event time ([record]'s `atMs`), rendered with `java.time` (thread safe), never a shared
 *   SimpleDateFormat.
 * - [AlwaysOnRedactor.clean] runs on the thread that writes, before the lock: on `cv-always-on` for a main-thread caller, so no
 *   regex pass runs on main and nothing reaches the disk uncleaned.
 * - The lock is held for the append only. An append that finds the file over [maxBytes] posts ONE trim to `cv-always-on`: read
 *   up to the last whole line, keep the newer half, write a temp file, and under the lock only copy what was appended meanwhile
 *   and rename (design §2.1, review M5). An off-main appender waits on the lock for at most that copy and rename.
 */
internal class AlwaysOnFile(private val fileName: String, private val maxBytes: Int, laneMax: Int, private val oneLine: Boolean = false) {

    /** Held for an append, and for a trim's tail copy and rename. A lock with a timed wait, for a flush's deadline. */
    private val lock = java.util.concurrent.locks.ReentrantLock()

    /** This file's own queue on the writer (round 2 M1): its bound and its drop marker belong to this file alone. */
    private val lane = AlwaysOnWriter.lane(fileName, laneMax)

    init {
        all += this
    }
    private val trimQueued = AtomicBoolean(false)

    /** Tests: the lock a write holds for its append (MainThreadPostTest holds it to show a main-thread write never waits). */
    internal val lockForTest: java.util.concurrent.locks.ReentrantLock get() = lock

    /** Writes [line] at [atMs]: posted when called on the main thread, written at once otherwise. Never throws. */
    @LegacyAlwaysOnLine
    fun record(context: Context, line: String, atMs: Long) {
        // The latest application context (one volatile write): the writer thread's crash note goes to this app's files.
        AlwaysOnWriter.crashContext = context.applicationContext ?: context
        val text = if (oneLine) CallEndLog.singleLine(line) else line
        runCatching { AlwaysOnWriter.submit(atMs, { at, l -> appendNow(context, at, l) }, text, lane) }
    }

    /**
     * [record] for a [SafeLine] (BabApps #484, F0b): posted unbuilt from the main thread and built on `cv-always-on`. A line is one
     * entry: its line breaks become spaces when it is written.
     */
    fun record(context: Context, line: SafeLine, atMs: Long) {
        AlwaysOnWriter.crashContext = context.applicationContext ?: context
        runCatching { AlwaysOnWriter.submit(atMs, { at, l -> appendNow(context, at, CallEndLog.singleLine(l)) }, line, lane) }
    }

    /**
     * The file's text after a bounded flush of the writer, or null when it is absent, empty or unreadable: its entries in the order
     * of their events' epoch times (round 2 L5), each line in the usual `yyyy-MM-dd HH:mm:ss.SSS text` form.
     */
    fun readForReport(context: Context): String? {
        AlwaysOnWriter.flush(AlwaysOnWriter.READ_FLUSH_MS)
        return runCatching { file(context).takeIf { it.exists() && it.length() > 0 }?.readText()?.let(::inEventOrder) }.getOrNull()
    }

    private fun file(context: Context) = File(context.filesDir, fileName)

    private fun appendNow(context: Context, atMs: Long, raw: String) {
        // Cleaned once, here, before the lock: the pattern work never runs while another writer waits.
        val safe = AlwaysOnRedactor.clean(raw)
        if (!lockWithinFlush()) {
            // A flush (the crash handler's, a reader's) ran out of time on this file's lock: the line goes back to the writer,
            // which waits as long as it takes (round 2, Kotlin LOW2). Its time is kept; the report sorts by it.
            AlwaysOnWriter.repost(atMs, { at, l -> appendNow(context, at, l) }, raw, lane)
            return
        }
        val over = try {
            runCatching {
                val f = file(context)
                f.appendText("${stamp(atMs)}$EPOCH_MARK$atMs $safe\n")
                f.length() > maxBytes
            }.onFailure { AlwaysOnWriter.noteFailure("append $fileName", it) }.getOrDefault(false)
        } finally {
            lock.unlock()
        }
        if (over && trimQueued.compareAndSet(false, true)) {
            AlwaysOnWriter.postChore {
                try {
                    trim(context)
                } finally {
                    trimQueued.set(false)
                }
            }
        }
    }

    /** Takes [lock]; inside a flush only until the flush's deadline. False: not taken. */
    private fun lockWithinFlush(): Boolean {
        val left = AlwaysOnWriter.flushNanosLeft() ?: return true.also { lock.lock() }
        return try {
            left > 0 && lock.tryLock(left, java.util.concurrent.TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /** On `cv-always-on` only. Keeps the newer half of the whole lines; a file rewritten or removed meanwhile is left alone. */
    private fun trim(context: Context) {
        lastTrimThreadForTest = Thread.currentThread().name
        val f = file(context)
        val bytes = runCatching { f.readBytes() }.getOrNull() ?: return
        val end = bytes.lastIndexOf('\n'.code.toByte()) + 1
        if (end <= maxBytes) return
        val text = String(bytes, 0, end, Charsets.UTF_8)
        val kept = text.substring(text.length / 2).substringAfter('\n')
        val temp = File(context.filesDir, "$fileName.trim")
        if (runCatching { temp.writeText(kept) }.isFailure) {
            temp.delete()
            return
        }
        lock.lock()
        try {
            runCatching {
                val now = f.length()
                if (now < end) {
                    temp.delete()
                    return@runCatching
                }
                if (now > end) {
                    RandomAccessFile(f, "r").use { r ->
                        r.seek(end.toLong())
                        val tail = ByteArray((now - end).toInt())
                        r.readFully(tail)
                        temp.appendBytes(tail)
                    }
                }
                if (!temp.renameTo(f)) temp.delete()
            }.onFailure { temp.delete() }
        } finally {
            lock.unlock()
        }
    }

    internal companion object {
        private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

        private fun stamp(atMs: Long): String = STAMP.format(Instant.ofEpochMilli(atMs).atZone(ZoneId.systemDefault()))

        /**
         * After the local stamp on disk: `@<epoch ms>`, the event's own time, so the report orders by it and not by the local
         * clock string, which a DST fall-back, a time-zone change or a clock step scrambles (round 2 L5). Taken off at read.
         */
        private const val EPOCH_MARK = "@"

        /** A line that starts an entry: the local stamp, then the epoch mark of a line written since round 2 (older: none). */
        private val ENTRY = Regex("""^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3})(?:@(\d{1,19}))? """)

        /**
         * [text]'s entries (a line with a stamp, and the lines after it without one) sorted by their epoch time, stable, with the
         * mark taken off. An older line with no mark is placed by its local stamp; anything before the first stamp stays first.
         */
        internal fun inEventOrder(text: String): String {
            val entries = mutableListOf<Pair<Long, StringBuilder>>()
            for (line in text.trimEnd('\n').split('\n')) {
                val m = ENTRY.find(line)
                if (m == null) {
                    if (entries.isEmpty()) entries += Long.MIN_VALUE to StringBuilder(line) else entries.last().second.append('\n').append(line)
                    continue
                }
                val key = m.groupValues[2].toLongOrNull() ?: localEpoch(m.groupValues[1]) ?: entries.lastOrNull()?.first ?: Long.MIN_VALUE
                entries += key to StringBuilder(m.groupValues[1]).append(' ').append(line.substring(m.range.last + 1))
            }
            return entries.sortedBy { it.first }.joinToString("\n", postfix = "\n") { it.second }
        }

        private fun localEpoch(stamp: String): Long? = runCatching {
            java.time.LocalDateTime.parse(stamp, STAMP).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrNull()

        private val all = java.util.concurrent.CopyOnWriteArrayList<AlwaysOnFile>()

        /**
         * The report header's line (round 2 L6): each always-on file's size against its cap. A file far over its cap says the
         * writer, which trims, is stalled.
         */
        fun sizesLine(context: Context): String = "Always-on files: " + all.joinToString(" ") { f ->
            // length() is 0 for a missing file: an app-private java.io.File, no provider involved.
            val size = runCatching { f.file(context).length() }.getOrNull()
            "${f.fileName}=${size ?: "?"}/${f.maxBytes} bytes"
        }

        /** Tests: the thread the last trim ran on (it must be `cv-always-on`). */
        @Volatile var lastTrimThreadForTest: String? = null
    }
}
