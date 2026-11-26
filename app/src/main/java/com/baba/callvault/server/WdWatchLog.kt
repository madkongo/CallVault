/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.io.File

/**
 * The recorder's bounded ring of [WdWatchRecord]s, kept in every folder of [dirs] (its own storage, and a copy in the app's external files folder that the app
 * can read with no recorder up). A file holds at most [maxRecords]; when full it becomes `<name>.1` and a new one starts, so a record is appended, never rewritten.
 * Sequence numbers keep rising across recorder restarts: they continue from the newest record on disk.
 *
 * Answers to the app come from an IN-MEMORY MIRROR of the newest [MIRROR_CAP] records: no file I/O on the binder thread, and the lock is held only for memory (never
 * across a disk write or a spawn). A torn last line (a crash mid-append) is separated from the next record by a newline, so one torn record loses itself and not its successor;
 * the reader finds the missing sequence number.
 */
class WdWatchLog(private val dirs: List<File>, private val name: String = FILE_NAME, private val maxRecords: Int = 64) {

    private val lock = Any()
    private val fileLock = Any()
    private val mirror = ArrayDeque<WdWatchRecord>()
    private var nextSeq: Long = 1L
    private var activeLines = 0

    init {
        val rows = readAll()
        rows.takeLast(MIRROR_CAP).forEach { mirror.addLast(it) }
        nextSeq = (rows.maxOfOrNull { it.seq } ?: 0L) + 1
        activeLines = dirs.firstNotNullOfOrNull { d -> runCatching { File(d, name).takeIf { it.exists() }?.readLines()?.count { it.isNotBlank() } }.getOrNull() } ?: 0
    }

    /** Appends [make]'s record (given its sequence number) to every folder and returns it. [make] must only build the record: no read, no spawn. */
    fun append(make: (seq: Long) -> WdWatchRecord): WdWatchRecord {
        val record: WdWatchRecord
        synchronized(lock) {
            record = make(nextSeq++)
            mirror.addLast(record)
            while (mirror.size > MIRROR_CAP) mirror.removeFirst()
        }
        synchronized(fileLock) {
            val rotate = activeLines >= maxRecords
            for (dir in dirs) runCatching { appendTo(dir, record.encode(), rotate) }
            activeLines = if (rotate) 1 else activeLines + 1
        }
        return record
    }

    private fun appendTo(dir: File, line: String, rotate: Boolean) {
        dir.mkdirs()
        val active = File(dir, name)
        if (rotate && active.exists()) {
            val old = File(dir, "$name.1")
            // Rename over the older file in one step: a crash here keeps one of the two, never neither.
            active.renameTo(old)
            old.setReadable(true, false)
        }
        // A torn last line must not swallow this record.
        if (active.exists() && active.length() > 0 && !endsWithNewline(active)) active.appendText("\n")
        active.appendText(line + "\n")
        active.setReadable(true, false)
    }

    private fun endsWithNewline(f: File): Boolean = java.io.RandomAccessFile(f, "r").use { r -> r.seek(r.length() - 1); r.read() == '\n'.code }

    /** Every record the first readable folder holds, oldest first (a disk read: start-up only). */
    fun readAll(): List<WdWatchRecord> {
        for (dir in dirs) {
            val rows = listOf(File(dir, "$name.1"), File(dir, name)).flatMap { f -> runCatching { f.readLines() }.getOrDefault(emptyList()) }
                .mapNotNull { WdWatchRecord.parse(it) }
            if (rows.isNotEmpty()) return rows
        }
        return emptyList()
    }

    /**
     * From the mirror. With a boot (>= 0): that boot's records after [seq], oldest first, at most [limit]; the caller pages with the last seq it got.
     * With a negative boot: the newest [limit] records of any boot, oldest first.
     */
    fun since(boot: Int, seq: Long, limit: Int = ANSWER_CAP): List<WdWatchRecord> = synchronized(lock) {
        if (boot < 0) mirror.toList().takeLast(limit) else mirror.filter { it.boot == boot && it.seq > seq }.take(limit)
    }

    fun lastSeq(): Long = synchronized(lock) { nextSeq - 1 }

    companion object {
        const val FILE_NAME = "callvault-wd.log"
        const val ANSWER_CAP = 64
        const val MIRROR_CAP = 128
    }
}
