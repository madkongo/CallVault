/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import java.io.File
import java.io.FileNotFoundException
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * The staging documents CallVault is creating or created in the user's folder and has not yet renamed or removed (G16 §2.4, r4
 * R3-1; round 2: keyed by publish id).
 *
 * The external-storage provider leaves dot-files out of listings (HideRecordings.findMarker, measured on the OP9), so a hidden
 * `.<base>.cvpart.<ext>` left by a killed publish can be found only through this register. A row is written BEFORE the document is
 * created ([State.CREATING], no URI yet), gets its URI once the create returns ([State.STAGED]), and is removed when the rename gave
 * the caller its final URI, or the document was deleted by that URI.
 *
 * A file in `noBackupFilesDir`, not recordings.db: it describes documents in the user's folder, not catalog rows, and must outlive a
 * destructive fallback of the database (checklist 7). Each write is atomic through [StagingNote.writeAtomically] (no second
 * atomic-write body), bounded at [WRITE_CAP_MS]. Reading fails CLOSED (round 2, M2): a missing file is empty, but any other read
 * error is UNKNOWN and every write is refused, so a glitch never rewrites the file with fewer rows. A line this version cannot decode
 * is kept as written, never dropped.
 */
class StagingRegister(private val file: File) {

    enum class Caller { CALL, VOIP, WAITING, RESCUE, REPAIR, MERGE }

    enum class State { CREATING, STAGED }

    data class Row(
        val publishId: String,
        val state: State,
        /** The staging document; null while [State.CREATING]. */
        val uri: String?,
        val hiddenName: String,
        val folder: String,
        val createdAt: Long,
        val caller: Caller,
        val finalName: String,
        val expectedSize: Long,
        val privatePath: String,
        val mergeInputs: List<String> = emptyList(),
        /** When the sweep may judge it again (round 2, M3); 0 = once it is old enough. */
        val nextJudgeAt: Long = 0L,
        /** How many times the sweep kept it (its backoff step). */
        val kept: Int = 0,
    ) {
        fun encode(): String = listOf(
            VERSION, publishId, state.name, uri.orEmpty(), hiddenName, folder, createdAt.toString(), caller.name, finalName,
            expectedSize.toString(), privatePath, mergeInputs.joinToString(",") { enc(it) }, nextJudgeAt.toString(), kept.toString(),
        ).joinToString("\t") { enc(it) }

        companion object {
            /** A v2 row, or a round-1 row (keyed by its URI: STAGED); null when the line is not one this version reads. */
            fun decode(line: String): Row? = runCatching {
                val p = line.split('\t').map { dec(it) }
                when {
                    p.firstOrNull() == VERSION && p.size >= V2_FIELDS -> Row(
                        p[1], State.valueOf(p[2]), p[3].ifEmpty { null }, p[4], p[5], p[6].toLong(), Caller.valueOf(p[7]), p[8], p[9].toLong(),
                        p[10], inputs(p[11]), p[12].toLong(), p[13].toInt(),
                    )
                    // Round 1: uri, folder, createdAt, caller, publishId, finalName, expectedSize, privatePath, mergeInputs.
                    p.size == V1_FIELDS -> Row(
                        p[4], State.STAGED, p[0], RecordingNames.hiddenStagingName(p[5]), p[1], p[2].toLong(), Caller.valueOf(p[3]), p[5],
                        p[6].toLong(), p[7], inputs(p[8]),
                    )
                    else -> null
                }
            }.getOrNull()

            private fun inputs(s: String) = s.split(',').filter { it.isNotEmpty() }.map { dec(it) }
        }
    }

    /** The register's content: its rows, and every line it could not decode (written back as it was). */
    private data class Content(val rows: List<Row>, val unknownLines: List<String>)

    private val lock = Any()

    /** Every row, or null when the file could not be read (UNKNOWN, never "empty"). */
    fun rowsOrNull(): List<Row>? = synchronized(lock) { readLocked()?.rows }

    /** Every row for a READER, who then acts on nothing when the register cannot be read. Writers never use this. */
    fun rows(): List<Row> = rowsOrNull().orEmpty()

    fun find(publishId: String): Row? = rows().firstOrNull { it.publishId == publishId }

    /** Adds [row], replacing one with the same publish id. False when it is not on disk: UNKNOWN, the caller creates nothing. */
    fun put(row: Row, durable: Boolean): Boolean = write(durable) { rows -> rows.filterNot { it.publishId == row.publishId } + row }

    /** Changes the row of [publishId] when there is one. */
    fun update(publishId: String, durable: Boolean, change: (Row) -> Row): Boolean =
        write(durable) { rows -> rows.map { if (it.publishId == publishId) change(it) else it } }

    /** Removes the row of [publishId]. True when it is gone (or was never there). */
    fun remove(publishId: String, durable: Boolean): Boolean = write(durable) { rows -> rows.filterNot { it.publishId == publishId } }

    private fun readLocked(): Content? = try {
        val rows = ArrayList<Row>()
        val unknown = ArrayList<String>()
        readForTest?.invoke()
        file.readLines().forEach { line -> if (line.isNotBlank()) Row.decode(line)?.let { rows += it } ?: unknown.add(line) }
        Content(rows, unknown)
    } catch (e: FileNotFoundException) {
        Content(emptyList(), emptyList())
    } catch (e: Exception) {
        null
    }

    private fun write(durable: Boolean, change: (List<Row>) -> List<Row>): Boolean {
        // Private file I/O, still bounded, so a stuck disk never holds a call end; a second writer queues behind it.
        val result = BoundedCall.run(SLOT, WRITE_CAP_MS, queueMs = WRITE_CAP_MS) {
            synchronized(lock) {
                val before = readLocked() ?: return@synchronized false // unreadable: refuse, never erase rows
                val after = change(before.rows)
                if (after == before.rows) return@synchronized true
                file.parentFile?.mkdirs()
                StagingNote.writeAtomically(file, (after.map { it.encode() } + before.unknownLines).joinToString("\n"), durable)
            }
        }
        val ok = result is BoundedResult.Done && result.value
        if (ok && !durable) NoteSync.later(file)
        return ok
    }

    companion object {
        const val FILE_NAME = "staging_docs.tsv"
        private const val SLOT = "staging-register-write"
        private const val VERSION = "v2"
        private const val V2_FIELDS = 14
        private const val V1_FIELDS = 9

        /** The bound of one register write (round 2): a timeout is UNKNOWN, and the publish creates nothing. */
        const val WRITE_CAP_MS = 2_000L

        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
        private fun dec(s: String): String = URLDecoder.decode(s, "UTF-8")

        /** Test hook: runs before each read, so a test can make it throw. */
        @Volatile internal var readForTest: (() -> Unit)? = null

        @Volatile private var instance: StagingRegister? = null

        /** Test hook: a register in a test folder. */
        @Volatile internal var forTest: StagingRegister? = null

        fun of(context: Context): StagingRegister = forTest ?: instance ?: synchronized(this) {
            instance ?: StagingRegister(File(context.noBackupFilesDir, FILE_NAME)).also { instance = it }
        }

        /** The sweep's backoff after it kept a row (round 2, M3): 1 h, 6 h, 24 h, then daily. */
        fun backoffMs(kept: Int): Long = when {
            kept <= 1 -> 60 * 60_000L
            kept == 2 -> 6 * 60 * 60_000L
            else -> 24 * 60 * 60_000L
        }

        /**
         * Whether a row needs the rescue to run (round 2, M3): CREATING or STAGED, old enough to judge ([minAgeMs]), past its
         * backoff, and not a publish live in this process.
         */
        fun needsWork(row: Row, nowMs: Long, minAgeMs: Long, live: Set<String>): Boolean =
            row.publishId !in live && nowMs - row.createdAt > minAgeMs && nowMs >= row.nextJudgeAt
    }
}
