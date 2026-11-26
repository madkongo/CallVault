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
 * can read with no recorder up). A file holds at most [maxRecords]; when full it becomes `<name>.1` (the older one is dropped) and a new one starts, so a
 * record is appended, never rewritten. Sequence numbers keep rising across recorder restarts: they continue from the newest record on disk.
 * Copies are best effort: the first folder is the one answers come from.
 */
class WdWatchLog(private val dirs: List<File>, private val name: String = FILE_NAME, private val maxRecords: Int = 64) {

    private val lock = Any()
    private var nextSeq: Long = readAll().maxOfOrNull { it.seq }?.plus(1) ?: 1L

    /** Appends [make]'s record (given its sequence number) to every folder and returns it. */
    fun append(make: (seq: Long) -> WdWatchRecord): WdWatchRecord = synchronized(lock) {
        val record = make(nextSeq++)
        for (dir in dirs) runCatching { appendTo(dir, record.encode()) }
        record
    }

    private fun appendTo(dir: File, line: String) {
        dir.mkdirs()
        val active = File(dir, name)
        if (active.exists() && active.readLines().count { it.isNotBlank() } >= maxRecords) {
            val old = File(dir, "$name.1")
            old.delete()
            active.renameTo(old)
            old.setReadable(true, false)
        }
        active.appendText(line + "\n")
        active.setReadable(true, false)
        active.setWritable(true, false)
    }

    /** Every record the first readable folder holds, oldest first. */
    fun readAll(): List<WdWatchRecord> = synchronized(lock) {
        for (dir in dirs) {
            val rows = listOf(File(dir, "$name.1"), File(dir, name)).flatMap { f -> runCatching { f.readLines() }.getOrDefault(emptyList()) }
                .mapNotNull { WdWatchRecord.parse(it) }
            if (rows.isNotEmpty()) return rows
        }
        emptyList()
    }

    /** The records after the cursor, at most [limit], newest kept; with a different boot, every record. */
    fun since(boot: Int, seq: Long, limit: Int = ANSWER_CAP): List<WdWatchRecord> =
        readAll().filter { it.boot != boot || it.seq > seq }.takeLast(limit)

    fun lastSeq(): Long = synchronized(lock) { nextSeq - 1 }

    companion object {
        const val FILE_NAME = "callvault-wd.log"
        const val ANSWER_CAP = 64
    }
}
