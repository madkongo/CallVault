/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * The one journal store of merges and un-merges (BabApps #582, design D1). A run writes its journal BEFORE it touches anything; the
 * journal names every recording the run will touch, and those names are the protected set [MergeGuard] answers from.
 *
 * - Folder `filesDir/run-journal/`, file `<kind>-<sha256(key)[0..12]>.tsv`. The key is the output name of a merge and the merged name
 *   of an un-merge.
 * - Every write is the whole file, written beside itself (`*.new`), synced, renamed over the old one, and then the FOLDER is synced:
 *   a write counts as done only when that sync succeeded (a rename lost in a crash could bring back an older step).
 * - A `*.new` file is never read as a journal; a file that was read whole but has no header is not "empty" (see [read]).
 * - This object is the only writer, and it tells [MergeGuard] of every write and delete, so the in-memory mirror tells the truth.
 */
internal object RunJournal {

    const val FOLDER = "run-journal"
    const val SUFFIX = ".tsv"
    const val TEMP_SUFFIX = ".new"
    const val BAD_SUFFIX = ".bad"
    private const val HASH_BYTES = 12

    enum class Kind(val word: String) { MERGE("merge"), UNMERGE("unmerge") }

    /** Merge: CLAIMED → JOINING → PUBLISHING → PUBLISHED → CATALOGUED. Un-merge: CLAIMED → PUBLISHING (its part lines carry the rest). */
    enum class Step { CLAIMED, JOINING, PUBLISHING, PUBLISHED, CATALOGUED }

    /** Why a name is in a journal. */
    enum class Role(val word: String) { INPUT("input"), OUTPUT("output"), MERGED("merged"), PART("part") }

    data class Named(val role: Role, val name: String)

    /** A part's hidden staging document, as its publish's `onCreated` reported it. */
    data class Hidden(val publishId: String, val uri: String)

    /** Everything one journal holds. [parts]: un-merge part name to its published URI, null while PENDING (D8). */
    data class Journal(
        val kind: Kind,
        val key: String,
        val step: Step = Step.CLAIMED,
        val names: List<Named> = emptyList(),
        val attempts: Int = 0,
        val noticed: Boolean = false,
        val parked: Boolean = false,
        val waits: Int = 0,
        val expect: Long? = null,
        val publishId: String? = null,
        val hidden: String? = null,
        val uri: String? = null,
        val staging: String? = null,
        val retire: Boolean = false,
        val wasMerge: Set<String> = emptySet(),
        val carried: Boolean = false,
        val parts: Map<String, String?> = emptyMap(),
        val partHidden: Map<String, Hidden> = emptyMap(),
    ) {
        val nameSet: Set<String> get() = names.mapTo(LinkedHashSet()) { it.name }

        /** Touched: something of the user's may have changed (step PUBLISHING or later). Only an untouched journal is deleted by a run's `finally`. */
        val touched: Boolean get() = step >= Step.PUBLISHING

        fun namesOf(role: Role): List<String> = names.filter { it.role == role }.map { it.name }

        /** The merge output that must stay hidden (design D17), or null. */
        val pendingOutput: String? get() = if (kind == Kind.MERGE && step < Step.CATALOGUED) namesOf(Role.OUTPUT).firstOrNull() else null
    }

    /** What a read of one file found. */
    sealed interface Read {
        data class Ok(val journal: Journal) : Read

        /** Read whole, but no header or kind: every `#name` line that still parses (D16 case 2). */
        data class Damaged(val names: Set<String>) : Read
    }

    fun folder(filesDir: File) = File(filesDir, FOLDER)

    fun fileOf(filesDir: File, kind: Kind, key: String) = File(folder(filesDir), fileNameOf(kind, key))

    fun fileNameOf(kind: Kind, key: String) = "${kind.word}-${hashOf(key)}$SUFFIX"

    /** True for a name or URI that can be journaled (no tab, CR or LF). */
    fun journalable(text: String) = text.none(::isBreak)

    /** Reads [file]. Throws [IOException] when the read itself fails: that is an I/O fault, never a damaged file (N3). */
    fun read(file: File): Read = parse(file.readText())

    /** Parses one journal's text; a torn last line (no end of line) is ignored. */
    fun parse(text: String): Read {
        val rows = text.substring(0, text.lastIndexOf('\n') + 1).lineSequence().filter { it.isNotEmpty() }.map { it.split('\t') }.toList()
        val key = rows.firstOrNull { it.size == 2 && it[0] == "#" && it[1].isNotEmpty() }?.get(1)
        val kind = rows.firstOrNull { it.size == 2 && it[0] == "#kind" }?.get(1)?.let { w -> Kind.entries.firstOrNull { it.word == w } }
        val names = rows.filter { it.size == 3 && it[0] == "#name" && it[2].isNotEmpty() }
            .mapNotNull { r -> Role.entries.firstOrNull { it.word == r[1] }?.let { Named(it, r[2]) } }
        if (key == null || kind == null) return Read.Damaged(names.mapTo(LinkedHashSet()) { it.name })
        fun one(tag: String) = rows.firstOrNull { it.size == 2 && it[0] == tag }?.get(1)
        return Read.Ok(
            Journal(
                kind = kind,
                key = key,
                step = one("#step")?.let { s -> Step.entries.firstOrNull { it.name == s } } ?: Step.CLAIMED,
                names = names,
                attempts = one("#attempts")?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                noticed = one("#noticed") == "1",
                parked = one("#parked") == "1",
                waits = one("#waits")?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                expect = one("#expect")?.toLongOrNull(),
                publishId = one("#publish"),
                hidden = one("#hidden"),
                uri = one("#uri"),
                staging = one("#staging"),
                retire = one("#retire") == "1",
                wasMerge = rows.filter { it.size == 2 && it[0] == "#wasmerge" }.mapTo(LinkedHashSet()) { it[1] },
                carried = one("#carried") == "1",
                parts = rows.filter { it.size == 2 && !it[0].startsWith("#") && it[0].isNotEmpty() }
                    .associateTo(LinkedHashMap()) { it[0] to it[1].takeIf { u -> u != PENDING } },
                partHidden = rows.filter { it.size == 4 && it[0] == "#phidden" }.associateTo(LinkedHashMap()) { it[1] to Hidden(it[2], it[3]) },
            )
        )
    }

    /** The text of [j]. Throws [IOException] for a value that cannot be journaled. */
    fun render(j: Journal): String {
        val sb = StringBuilder()
        fun line(vararg cols: String) {
            cols.forEach { if (!journalable(it) || it.isEmpty()) throw IOException("a value cannot be journaled") }
            sb.append(cols.joinToString("\t")).append('\n')
        }
        line("#", j.key)
        line("#kind", j.kind.word)
        line("#step", j.step.name)
        line("#attempts", j.attempts.toString())
        if (j.noticed) line("#noticed", "1")
        if (j.parked) line("#parked", "1")
        if (j.waits > 0) line("#waits", j.waits.toString())
        j.names.forEach { line("#name", it.role.word, it.name) }
        j.expect?.let { line("#expect", it.toString()) }
        j.publishId?.let { line("#publish", it) }
        j.hidden?.let { line("#hidden", it) }
        j.uri?.let { line("#uri", it) }
        j.staging?.let { line("#staging", it) }
        if (j.kind == Kind.MERGE) line("#retire", if (j.retire) "1" else "0")
        j.wasMerge.forEach { line("#wasmerge", it) }
        if (j.carried) line("#carried", "1")
        j.partHidden.forEach { (part, h) -> line("#phidden", part, h.publishId, h.uri) }
        j.parts.forEach { (part, uri) -> line(part, uri ?: PENDING) }
        return sb.toString()
    }

    /** Writes [j] whole and tells [MergeGuard]. Throws [IOException] when the write or its folder sync failed: the write did not happen. */
    @Synchronized
    fun write(filesDir: File, j: Journal) {
        val file = fileOf(filesDir, j.kind, j.key)
        replaceAtomically(file, render(j))
        MergeGuard.onWritten(file.name, j)
    }

    /** Reads, changes and writes one journal; null when there is none (or it is damaged). Throws [IOException] as [write]. */
    @Synchronized
    fun update(filesDir: File, kind: Kind, key: String, change: (Journal) -> Journal): Journal? {
        val file = fileOf(filesDir, kind, key)
        if (!file.isFile) return null
        val current = (read(file) as? Read.Ok)?.journal ?: return null
        return change(current).also { write(filesDir, it) }
    }

    /** The journal of [kind]/[key], or null when there is none or it cannot be read or parsed. */
    @Synchronized
    fun find(filesDir: File, kind: Kind, key: String): Journal? {
        val file = fileOf(filesDir, kind, key)
        if (!file.isFile) return null
        return try {
            (read(file) as? Read.Ok)?.journal
        } catch (_: IOException) {
            null
        }
    }

    /** Removes the journal file named [fileName] (a `.tsv` or a quarantined `.bad`). False when it could not be removed; the names then stay held. */
    @Synchronized
    fun deleteFile(filesDir: File, fileName: String): Boolean {
        val removed = try {
            Files.deleteIfExists(File(folder(filesDir), fileName).toPath())
            true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (removed) MergeGuard.onDeleted(fileName)
        return removed
    }

    fun delete(filesDir: File, kind: Kind, key: String): Boolean = deleteFile(filesDir, fileNameOf(kind, key))

    /** Every readable journal now, with its file name; a file that cannot be read or parsed is left out (the card lists those from [MergeGuard]). */
    @Synchronized
    fun all(filesDir: File): List<Pair<String, Journal>> =
        folder(filesDir).listFiles().orEmpty().filter { it.name.endsWith(SUFFIX) }.sortedBy { it.name }.mapNotNull { f ->
            val j = try { (read(f) as? Read.Ok)?.journal } catch (_: IOException) { null }
            j?.let { f.name to it }
        }

    /** Test seam for the world: the folder sync after a rename. Production syncs the folder through `android.system.Os`. */
    internal var syncFolder: (File) -> Unit = ::syncDirectory

    private fun replaceAtomically(target: File, text: String) {
        val dir = target.parentFile ?: throw IOException("no folder")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("no journal folder")
        val temp = File(dir, target.name + TEMP_SUFFIX)
        FileChannel.open(temp.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use {
            it.write(ByteBuffer.wrap(text.toByteArray()))
            it.force(true)
        }
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        syncFolder(dir)
    }

    /**
     * fsync of the folder itself (D1, F11): a rename is durable only then (Linux fsync(2), 📐 android-platform-facts storage-saf-drive.md).
     * `android.system.Os` on the phone. Where Os cannot open the folder (a JVM without Android's native layer, or Robolectric, whose
     * open() refuses a folder with EIO), the same folder is opened and synced through java.nio instead, and a failure there throws:
     * no failure is passed over, only the errno of the first open is not kept. A failed fsync always throws.
     */
    private fun syncDirectory(dir: File) {
        val fd = try {
            android.system.Os.open(dir.path, android.system.OsConstants.O_RDONLY, 0)
        } catch (_: android.system.ErrnoException) {
            null
        } catch (_: LinkageError) {
            null
        } catch (_: RuntimeException) {
            null
        }
        if (fd == null) {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
            return
        }
        try {
            android.system.Os.fsync(fd)
        } catch (e: android.system.ErrnoException) {
            throw IOException("the journal folder could not be synced", e)
        } finally {
            try {
                android.system.Os.close(fd)
            } catch (e: android.system.ErrnoException) {
                throw IOException("the journal folder could not be closed", e)
            }
        }
    }

    internal fun hashOf(name: String): String =
        MessageDigest.getInstance("SHA-256").digest(name.toByteArray()).take(HASH_BYTES).joinToString("") { "%02x".format(it) }

    private const val PENDING = "-"

    private fun isBreak(c: Char) = c == '\t' || c == '\n' || c == '\r'
}
