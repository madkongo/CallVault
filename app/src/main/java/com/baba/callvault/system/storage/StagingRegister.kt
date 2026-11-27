/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * The staging documents CallVault created in the user's folder and has not yet renamed or removed (G16 §2.4, r4 R3-1).
 *
 * The external-storage provider leaves dot-files out of listings (HideRecordings.findMarker, measured on the OP9), so a hidden
 * `.<base>.cvpart.<ext>` left by a killed publish can be found only by its URI or document id. This register holds that URI from
 * the moment the document exists (`onCreated`, before a byte is written) until the rename has given the caller its final URI, or
 * the document was deleted by that URI.
 *
 * A file in `noBackupFilesDir`, not recordings.db: it describes documents in the user's folder, not catalog rows, and must outlive a
 * destructive fallback of the database (checklist 7). One small TSV; every field URL-encoded. Each write is atomic through
 * [StagingNote.writeAtomically] (no second atomic-write body); [durable] is the caller's: false on the stop path, with the fsync on
 * [NoteSync]'s thread (N8), true in workers.
 */
class StagingRegister(private val file: File) {

    enum class Caller { CALL, VOIP, WAITING, RESCUE, REPAIR, MERGE }

    data class Row(
        val uri: String,
        val folder: String,
        val createdAt: Long,
        val caller: Caller,
        val publishId: String,
        val finalName: String,
        val expectedSize: Long,
        val privatePath: String,
        val mergeInputs: List<String> = emptyList(),
    ) {
        fun encode(): String = listOf(
            uri, folder, createdAt.toString(), caller.name, publishId, finalName, expectedSize.toString(), privatePath,
            mergeInputs.joinToString(",") { enc(it) },
        ).joinToString("\t") { enc(it) }

        companion object {
            fun decode(line: String): Row? = runCatching {
                val p = line.split('\t').map { dec(it) }
                if (p.size < 9) return null
                Row(
                    p[0], p[1], p[2].toLong(), Caller.valueOf(p[3]), p[4], p[5], p[6].toLong(), p[7],
                    p[8].split(',').filter { it.isNotEmpty() }.map { dec(it) },
                )
            }.getOrNull()
        }
    }

    private val lock = Any()

    /** Every row; an unreadable file reads as none, a torn line is skipped. */
    fun rows(): List<Row> = synchronized(lock) { readLocked() }

    fun find(uri: String): Row? = rows().firstOrNull { it.uri == uri }

    /** Adds [row], replacing one with the same URI. Returns whether it is on disk. */
    fun add(row: Row, durable: Boolean): Boolean = write(durable) { rows -> rows.filterNot { it.uri == row.uri } + row }

    /** Removes the row of [uri]. True when it is gone (or was never there). */
    fun remove(uri: String, durable: Boolean): Boolean = write(durable) { rows -> rows.filterNot { it.uri == uri } }

    private fun readLocked(): List<Row> =
        // A missing file throws FileNotFoundException: no rows yet.
        runCatching { file.readLines().mapNotNull { Row.decode(it) } }.getOrDefault(emptyList())

    private fun write(durable: Boolean, change: (List<Row>) -> List<Row>): Boolean {
        val ok = synchronized(lock) {
            val before = readLocked()
            val after = change(before)
            if (after == before) return true
            file.parentFile?.mkdirs()
            StagingNote.writeAtomically(file, after.joinToString("\n") { it.encode() }, durable)
        }
        if (ok && !durable) NoteSync.later(file)
        return ok
    }

    companion object {
        const val FILE_NAME = "staging_docs.tsv"

        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
        private fun dec(s: String): String = URLDecoder.decode(s, "UTF-8")

        @Volatile private var instance: StagingRegister? = null

        /** Test hook: a register in a test folder. */
        @Volatile internal var forTest: StagingRegister? = null

        fun of(context: Context): StagingRegister = forTest ?: instance ?: synchronized(this) {
            instance ?: StagingRegister(File(context.noBackupFilesDir, FILE_NAME)).also { instance = it }
        }
    }
}
