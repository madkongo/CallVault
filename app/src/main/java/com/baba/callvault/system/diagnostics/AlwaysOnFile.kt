/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.content.Context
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
internal class AlwaysOnFile(private val fileName: String, private val maxBytes: Int, laneMax: Int) {

    private val lock = Any()

    /** This file's own queue on the writer (round 2 M1): its bound and its drop marker belong to this file alone. */
    private val lane = AlwaysOnWriter.lane(fileName, laneMax)
    private val trimQueued = AtomicBoolean(false)

    /** Tests: the lock a write holds for its append (MainThreadPostTest holds it to show a main-thread write never waits). */
    internal val lockForTest: Any get() = lock

    /** Writes [line] at [atMs]: posted when called on the main thread, written at once otherwise. Never throws. */
    fun record(context: Context, line: String, atMs: Long) {
        runCatching { AlwaysOnWriter.submit(atMs, { at, l -> appendNow(context, at, l) }, line, lane) }
    }

    /** The file's text after a bounded flush of the writer, or null when it is absent, empty or unreadable. */
    fun readForReport(context: Context): String? {
        AlwaysOnWriter.flush(AlwaysOnWriter.READ_FLUSH_MS)
        return runCatching { file(context).takeIf { it.exists() && it.length() > 0 }?.readText() }.getOrNull()
    }

    private fun file(context: Context) = File(context.filesDir, fileName)

    private fun appendNow(context: Context, atMs: Long, raw: String) {
        // Cleaned once, here, before the lock: the pattern work never runs while another writer waits.
        val safe = AlwaysOnRedactor.clean(raw)
        val over = synchronized(lock) {
            runCatching {
                val f = file(context)
                f.appendText("${stamp(atMs)} $safe\n")
                f.length() > maxBytes
            }.getOrDefault(false)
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
        synchronized(lock) {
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
        }
    }

    internal companion object {
        private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

        private fun stamp(atMs: Long): String = STAMP.format(Instant.ofEpochMilli(atMs).atZone(ZoneId.systemDefault()))

        /** Tests: the thread the last trim ran on (it must be `cv-always-on`). */
        @Volatile var lastTrimThreadForTest: String? = null
    }
}
