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
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines
import java.io.File
import java.io.FileNotFoundException
import java.net.URLDecoder
import java.net.URLEncoder
import com.baba.callvault.integrations.adb.BoundedName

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

    /**
     * CREATING: written before the create, no URI yet. STAGED: the hidden part's URI is known. DIRECT (round 3, L2): the direct path's
     * document under the FINAL name, tracked until its copy is complete, so a partial is never left untracked under that name.
     */
    /** SUPERSEDED (round 3 follow-up): an earlier attempt of an owner whose newer attempt finished; only ever removed by URI. */
    enum class State { CREATING, STAGED, DIRECT, SUPERSEDED }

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
        /**
         * Round 3 (M1): the logical publish this attempt belongs to (a token's id, or G02-E's repair or save id). [publishId] is
         * FRESH per attempt, so a retry never overwrites the row of an earlier attempt's document.
         */
        val ownerKey: String = publishId,
        /**
         * Round 3: the private copy's content key when this attempt began, so a later attempt can recognise this attempt's document
         * after its rename even when the private copy was regenerated (G02-E's repair) and no longer has that key.
         */
        val contentKey: String? = null,
    ) {
        fun encode(): String = listOf(
            VERSION, publishId, state.name, uri.orEmpty(), hiddenName, folder, createdAt.toString(), caller.name, finalName,
            expectedSize.toString(), privatePath, mergeInputs.joinToString(",") { enc(it) }, nextJudgeAt.toString(), kept.toString(),
            ownerKey, contentKey.orEmpty(),
        ).joinToString("\t") { enc(it) }

        companion object {
            /** A v2 row, or a round-1 row (keyed by its URI: STAGED); null when the line is not one this version reads. */
            fun decode(line: String): Row? = runCatching {
                val p = line.split('\t').map { dec(it) }
                when {
                    p.firstOrNull() == VERSION && p.size >= V2_FIELDS -> Row(
                        p[1], State.valueOf(p[2]), p[3].ifEmpty { null }, p[4], p[5], p[6].toLong(), Caller.valueOf(p[7]), p[8], p[9].toLong(),
                        p[10], inputs(p[11]), p[12].toLong(), p[13].toInt(), p.getOrNull(14)?.ifEmpty { null } ?: p[1],
                        p.getOrNull(15)?.ifEmpty { null },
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

    /**
     * Every row, or null when the file could not be read (UNKNOWN, never "empty"). Round 3 (Kotlin L1): the read itself is bounded,
     * so a disk that hangs inside a writer's lock never holds a call end or the sweep; a timeout is UNKNOWN.
     */
    fun rowsOrNull(): List<Row>? {
        val r = BoundedCall.run(BoundedName.STAGING_REGISTER_READ, READ_CAP_MS, queueMs = READ_CAP_MS) { synchronized(lock) { readTracked() } ?: NO_ROWS }
        return (r as? BoundedResult.Done)?.value?.takeIf { it !== NO_ROWS }?.rows
    }

    /** Every row for a READER, who then acts on nothing when the register cannot be read. Writers never use this. */
    fun rows(): List<Row> = rowsOrNull().orEmpty()

    fun find(publishId: String): Row? = rows().firstOrNull { it.publishId == publishId }

    /** Adds [row], replacing one with the same publish id. False when it is not on disk: UNKNOWN, the caller creates nothing. */
    fun put(row: Row, durable: Boolean): Boolean = write(durable) { rows -> rows.filterNot { it.publishId == row.publishId } + row }

    /** Changes the row of [publishId] when there is one. */
    fun update(publishId: String, durable: Boolean, change: (Row) -> Row): Boolean =
        write(durable) { rows -> rows.map { if (it.publishId == publishId) change(it) else it } }

    /** Removes every row whose URI is [uri]. */
    fun removeUri(uri: String, durable: Boolean): Boolean = write(durable) { rows -> rows.filterNot { it.uri == uri } }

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

    /**
     * [readLocked], counting consecutive failures across process starts (round 3, Kotlin L2: never silently down). After
     * [MAX_FAILED_READS] the broken file is moved aside as `publish-register.broken-<time>` (kept for diagnosis), a fresh register
     * starts, and one always-on line says so. The hidden parts the old file named are then tracked by nothing: the sweep only ever
     * acts on rows, so they are kept, never deleted, and a later publish of the same private file resolves its own by content key.
     */
    private fun readTracked(): Content? {
        val content = readLocked()
        val failures = File(file.parentFile, file.name + FAIL_SUFFIX)
        if (content != null) {
            runCatching { failures.delete() } // a successful read starts the count again (a missing file deletes nothing)
            return content
        }
        // Spaced (round 3 follow-up): at most one failure counts per FAIL_SPACING_MS, so a burst of reads inside one publish never
        // moves a register aside that a moment's glitch made unreadable.
        val now = clock()
        val (seen, lastAt) = runCatching {
            failures.readText().trim().split(' ').let { it[0].toInt() to (it.getOrNull(1)?.toLong() ?: 0L) }
        }.getOrDefault(0 to 0L)
        if (seen > 0 && now - lastAt < FAIL_SPACING_MS) return null
        val count = seen + 1
        if (count < MAX_FAILED_READS) {
            runCatching { failures.writeText("$count $now") }
            return null
        }
        val aside = File(file.parentFile, "publish-register.broken-$now")
        val moved = runCatching { file.renameTo(aside) }.getOrDefault(false)
        runCatching { failures.delete() }
        // Every row that can still be read is carried into the fresh register (written with the next change).
        val salvaged = if (moved) salvage(aside) else emptyList()
        // Written at once, so the fresh register holds them even if the next access is a write of only its own row.
        if (salvaged.isNotEmpty()) StagingNote.writeAtomically(file, salvaged.joinToString("\n") { it.encode() }, durable = false)
        onBroken?.invoke(
            if (moved) SafeLine.of(RescueLines.REGISTER_BROKEN_MOVED, Arg.count(count), Arg.count(salvaged.size))
            else SafeLine.of(RescueLines.REGISTER_BROKEN_NOT_MOVED, Arg.count(count)),
        )
        return if (moved) Content(salvaged, emptyList()) else null
    }

    /** The rows of [broken] up to the first line that cannot be read. */
    private fun salvage(broken: File): List<Row> {
        val rows = ArrayList<Row>()
        runCatching {
            broken.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    Row.decode(line)?.let { rows += it }
                }
            }
        }
        return rows
    }

    private fun write(durable: Boolean, change: (List<Row>) -> List<Row>): Boolean {
        // Private file I/O, still bounded, so a stuck disk never holds a call end; a second writer queues behind it.
        val result = BoundedCall.run(BoundedName.STAGING_REGISTER_WRITE, WRITE_CAP_MS, queueMs = WRITE_CAP_MS) {
            synchronized(lock) {
                val before = readTracked() ?: return@synchronized false // unreadable: refuse, never erase rows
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
        private const val VERSION = "v2"
        private const val V2_FIELDS = 14
        private const val V1_FIELDS = 9

        /** The bound of one register write (round 2): a timeout is UNKNOWN, and the publish creates nothing. */
        const val WRITE_CAP_MS = 2_000L

        /** The bound of one register read (round 3, Kotlin L1). */
        const val READ_CAP_MS = 2_000L
        private const val FAIL_SUFFIX = ".failed-reads"

        /** Round 3 (Kotlin L2): after this many consecutive failed reads the file is moved aside. */
        const val MAX_FAILED_READS = 3

        /** At most one failed read counts per this long. */
        const val FAIL_SPACING_MS = 10 * 60_000L

        /** Test hook: the wall clock. */
        @Volatile internal var clock: () -> Long = { System.currentTimeMillis() }

        private val NO_ROWS = Content(emptyList(), emptyList())

        /** The always-on line for a register moved aside; set by [of]. */
        @Volatile internal var onBroken: ((SafeLine) -> Unit)? = null

        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
        private fun dec(s: String): String = URLDecoder.decode(s, "UTF-8")

        /** Test hook: runs before each read, so a test can make it throw. */
        @Volatile internal var readForTest: (() -> Unit)? = null

        @Volatile private var instance: StagingRegister? = null

        /** Test hook: a register in a test folder. */
        @Volatile internal var forTest: StagingRegister? = null

        /**
         * The register of the MAIN process only (round 3, Kotlin L3). Its lock and slot names do not protect across processes, so
         * nothing in `:drive` may open it (the start check in CutOffRescueWorker skips other processes).
         */
        fun of(context: Context): StagingRegister = forTest ?: instance ?: synchronized(this) {
            val app = context.applicationContext ?: context
            if (onBroken == null) onBroken = { line -> com.baba.callvault.system.diagnostics.CallEndLog.record(app, line) }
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
            row.caller != Caller.MERGE && row.publishId !in live && nowMs - row.createdAt > minAgeMs && nowMs >= row.nextJudgeAt
    }
}
