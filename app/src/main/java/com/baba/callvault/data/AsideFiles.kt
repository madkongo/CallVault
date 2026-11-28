/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The file-level steps of setting a database aside and bringing it back (G17-C, BabApps #447). Every step is a RENAME, never over
 * an existing name; nothing here deletes or overwrites a database file (NoDatabaseDeleteTest). Only our own journal and restore
 * request files are ever removed.
 *
 * A set is one database's files under one base name: `<base>`, `<base>-wal`, `<base>-shm`, `<base>-journal`, where the base is
 * `<db>.<tag>-<yyyyMMdd-HHmmss UTC>` with `-2`, `-3` ... when taken. The tag says why: `newer-v<N>` (written by a newer build),
 * `corrupt` (Android reported it damaged), `replaced` (the library in use, put aside so another could come back) or `held` (files
 * left over by an interrupted step).
 *
 * Order (M2): a set-aside moves the MAIN file first and a restore moves it LAST, so an interruption always leaves the live main
 * file ABSENT while a companion is still live. [SchemaGuard] never lets Room open a database in that state.
 */
internal object AsideFiles {

    /** The main file first. */
    val SUFFIXES: List<String> = listOf("", "-wal", "-shm", "-journal")
    val COMPANIONS: List<String> = SUFFIXES.drop(1)

    const val JOURNAL_SUFFIX = ".set-aside-pending"
    const val REQUEST_SUFFIX = ".restore-requested"

    private const val JOURNAL_MAGIC = "callvault-aside 2"
    private const val REQUEST_MAGIC = "callvault-restore 2"
    private const val END = "end"
    private const val MAX_NAME_TRIES = 50

    enum class Op { SET_ASIDE, RESTORE }

    enum class Tag(val word: String) { NEWER("newer-v"), CORRUPT("corrupt"), REPLACED("replaced"), HELD("held") }

    sealed interface Journal {
        data object Absent : Journal
        data class Valid(val op: Op, val base: String) : Journal
        data class Broken(val why: String) : Journal
    }

    /** One set-aside database as the folder shows it: its main file is present. */
    data class AsideSet(val fileName: String, val base: String, val tag: Tag, val nameVersion: Int?, val stampMs: Long?)

    /** Test seam: answers a rename instead of `File.renameTo` (null = the real rename). Never set in production. */
    @Volatile
    internal var renameOverride: ((File, File) -> Boolean)? = null

    /**
     * The names in [dir], or null when they cannot be known. A folder that does not exist yet (a fresh install) is empty; a folder
     * that exists but cannot be listed is UNKNOWN, never empty.
     */
    fun listing(dir: File): Set<String>? {
        dir.list()?.let { return it.toSet() }
        val parentNames = dir.parentFile?.list() ?: return null
        return if (dir.name in parentNames) null else emptySet()
    }

    /** The suffixes of [fileName] that are still under their live names. */
    fun live(names: Set<String>, fileName: String): List<String> = SUFFIXES.filter { "$fileName$it" in names }

    fun stamp(nowMs: Long): String =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(nowMs))

    fun baseFor(fileName: String, tag: Tag, nameVersion: Int?, nowMs: Long): String {
        val word = if (tag == Tag.NEWER) "${tag.word}${nameVersion ?: 0}" else tag.word
        return "$fileName.$word-${stamp(nowMs)}"
    }

    /** The first of `base`, `base-2`, `base-3` ... that no file (with any companion suffix) holds yet. */
    fun freeBase(names: Set<String>, base: String): String? =
        (1..MAX_NAME_TRIES).asSequence()
            .map { if (it == 1) base else "$base-$it" }
            .firstOrNull { candidate -> SUFFIXES.none { "$candidate$it" in names } && "$candidate$JOURNAL_SUFFIX" !in names }

    private fun pattern(fileName: String): Regex =
        Regex("^" + Regex.escape(fileName) + "\\.(newer-v([0-9]+)|corrupt|replaced|held)-([0-9]{8}-[0-9]{6})(-[0-9]+)?$")

    /** Whether [base] is a set-aside base name of [fileName] (a main file, not a companion). */
    fun isBase(fileName: String, base: String): Boolean = pattern(fileName).matches(base)

    /** Every set of [fileName] whose main file is present, oldest first. */
    fun sets(names: Set<String>, fileName: String): List<AsideSet> {
        val regex = pattern(fileName)
        return names.mapNotNull { name ->
            val m = regex.matchEntire(name) ?: return@mapNotNull null
            val word = m.groupValues[1]
            val tag = Tag.entries.firstOrNull { word.startsWith(it.word) } ?: return@mapNotNull null
            val stampMs = runCatching {
                SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(m.groupValues[3])?.time
            }.getOrNull()
            AsideSet(fileName, name, tag, m.groupValues[2].toIntOrNull(), stampMs)
        }.sortedWith(compareBy({ it.stampMs ?: 0L }, { it.base }))
    }

    /**
     * Moves one set. SET_ASIDE: live -> [base], main first. RESTORE: [base] -> live, main last. A name already taken at the target
     * is never renamed over: the move stops there. True when nothing of the set is left at its source.
     */
    fun move(dir: File, fileName: String, base: String, op: Op): Boolean {
        val order = if (op == Op.SET_ASIDE) SUFFIXES else COMPANIONS + ""
        for (suffix in order) {
            val names = listing(dir) ?: return false
            val (from, to) = if (op == Op.SET_ASIDE) "$fileName$suffix" to "$base$suffix" else "$base$suffix" to "$fileName$suffix"
            if (from !in names) continue
            if (to in names) return false
            if (!rename(File(dir, from), File(dir, to))) return false
        }
        return true
    }

    private fun rename(from: File, to: File): Boolean = renameOverride?.invoke(from, to) ?: from.renameTo(to)

    fun journalFile(dir: File, fileName: String): File = File(dir, fileName + JOURNAL_SUFFIX)
    fun requestFile(dir: File, fileName: String): File = File(dir, fileName + REQUEST_SUFFIX)

    /**
     * The journal is written whole, flushed to the disk (fsync) and only then put under its name; then the folder is synced so the
     * name is durable before any database file moves. Returns whether the folder sync worked (the file sync always must: it throws).
     */
    fun writeJournal(dir: File, fileName: String, op: Op, base: String): Boolean =
        writeDurably(journalFile(dir, fileName), listOf(JOURNAL_MAGIC, op.name, base, END))

    fun writeRequest(dir: File, fileName: String, base: String): Boolean =
        writeDurably(requestFile(dir, fileName), listOf(REQUEST_MAGIC, base, END))

    fun readJournal(dir: File, names: Set<String>, fileName: String): Journal {
        val file = journalFile(dir, fileName)
        if (file.name !in names) return Journal.Absent
        val lines = runCatching { file.readText().lines() }.getOrElse { return Journal.Broken("unreadable") }
        if (lines.size < 4 || lines[0] != JOURNAL_MAGIC || lines[3] != END) return Journal.Broken("torn")
        val op = Op.entries.firstOrNull { it.name == lines[1] } ?: return Journal.Broken("unknown step")
        if (!isBase(fileName, lines[2])) return Journal.Broken("unknown name")
        return Journal.Valid(op, lines[2])
    }

    /** The base a restore request names, null when there is none, or BROKEN when it cannot be read whole. */
    fun readRequest(dir: File, names: Set<String>, fileName: String): String? {
        val file = requestFile(dir, fileName)
        if (file.name !in names) return null
        val lines = runCatching { file.readText().lines() }.getOrElse { return BROKEN }
        if (lines.size < 3 || lines[0] != REQUEST_MAGIC || lines[2] != END || !isBase(fileName, lines[1])) return BROKEN
        return lines[1]
    }

    const val BROKEN = "<broken>"

    /** Puts a journal that cannot be read aside under its own new name (kept for a report), so it is never read again. */
    fun retireJournal(dir: File, fileName: String, nowMs: Long): Boolean {
        val file = journalFile(dir, fileName)
        return file.renameTo(File(dir, "${file.name}.unreadable-${stamp(nowMs)}-${System.nanoTime()}"))
    }

    /** Our own small files only: never a database file. */
    fun removeOwn(file: File): Boolean = file.delete()

    private fun writeDurably(target: File, lines: List<String>): Boolean {
        val tmp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write((lines.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(target)) throw IOException("not placed")
        return syncDir(target.parentFile)
    }

    /**
     * Makes the rename of the journal itself durable before any database file moves. Best effort: ext4 and f2fs keep renames in one
     * folder in order anyway, so a failure is told (by the caller) and does not stop the step.
     */
    private fun syncDir(dir: File?): Boolean {
        if (dir == null) return false
        return runCatching {
            val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
            try { Os.fsync(fd) } finally { Os.close(fd) }
            true
        }.getOrDefault(false)
    }
}
