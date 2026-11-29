/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import com.baba.callvault.data.AsideFiles.Journal
import com.baba.callvault.data.AsideFiles.Op
import com.baba.callvault.data.AsideFiles.Tag
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.io.File

/**
 * "Put this data aside and start a new library" (G17-C, design review r2 M5-2, carry "no permanent lock-out"), and the same move
 * for a database Android reports as damaged ([setAsideCorrupt], r2 M1). It RENAMES the database and its companions to a set-aside
 * name ([AsideFiles]); nothing is deleted and nothing is overwritten. Room then creates a new database, and the catalog is listed
 * again from the folders. [DataRestore] brings a set back.
 *
 * Crash safety: a journal, flushed to the disk, goes down BEFORE the first rename and is removed after the last. [resolvePending],
 * which [SchemaGuard] runs before it reads a file, finishes an interrupted step from the journal, or (journal unreadable) from the
 * files actually present. When it cannot tell, it HOLDS the database (r2 M2: fail closed): the guard refuses it like a newer one,
 * and Room never creates a database beside a leftover -wal or -shm.
 */
object DataSetAside {

    sealed interface Outcome {
        data class Done(val asideBase: String) : Outcome
        data class Failed(val reason: String) : Outcome
    }

    /** What [resolvePending] found. */
    internal sealed interface Resolve {
        /** Nothing pending, or a pending step finished: the database may be read. */
        data class Clear(val finished: Op? = null, val base: String? = null) : Resolve
        /** A step cannot be finished or undone safely: refuse the database. */
        data class Held(val why: String) : Resolve
    }

    const val JOURNAL_SUFFIX = AsideFiles.JOURNAL_SUFFIX

    /** Every rename of database files in the process takes this lock (set-aside, corruption set-aside, restore, finishing). */
    internal val lock = Any()

    /**
     * Sets [db] aside, if and only if the guard refuses it (NEWER, or HELD after an interrupted step). Never throws. A pending step is
     * finished first with ITS OWN name (Kotlin r1 M1), so a retry after a half-failed rename never splits the files over two names.
     * Afterwards the guard reads the files again, whatever happened. Lock order: the guard's lock is never taken inside this one.
     */
    fun setAside(context: Context, db: SchemaGuard.Db, nowMs: Long = System.currentTimeMillis()): Outcome {
        val app = context.applicationContext
        val verdict = runCatching { SchemaGuard.verdict(app, db) }.getOrNull()
        val (tag, version) = when (verdict) {
            is SchemaGuard.Verdict.Newer -> Tag.NEWER to verdict.found
            is SchemaGuard.Verdict.Held -> Tag.HELD to null
            else -> return refused(app, db.fileName, "not refused")
        }
        val dir = app.getDatabasePath(db.fileName).parentFile ?: return refused(app, db.fileName, "no database folder")
        val first = runCatching { synchronized(lock) { finishThenSetAside(app, dir, db.fileName, tag, version, nowMs) } }
            .getOrElse { Outcome.Failed(it.javaClass.simpleName) }
        // Either way the files decide the verdict again: a refused rename leaves a journal, which the read finishes or HOLDS.
        SchemaGuard.recheck(app, db)
        val stillRefused = runCatching { SchemaGuard.verdict(app, db).isRefused }.getOrDefault(true)
        if (stillRefused) return refused(app, db.fileName, (first as? Outcome.Failed)?.reason ?: "still refused")
        line(app, SafeLine.of(LibraryLines.SCHEMA_SET_ASIDE, Arg.code(db), Arg.count(version ?: -1)))
        // A first try that failed half way and was finished by the re-read is done too, under the journal's own name.
        return first as? Outcome.Done ?: Outcome.Done("")
    }

    /**
     * Android reported [file] damaged (r2 M1): its set is renamed to `<name>.corrupt-<time>` instead of deleted, and the framework
     * then creates a new, empty database under the live name. Never throws.
     */
    internal fun setAsideCorrupt(context: Context, file: File, nowMs: Long = System.currentTimeMillis()): Outcome {
        val app = context.applicationContext
        val dir = file.parentFile ?: return Outcome.Failed("no database folder")
        return runCatching {
            synchronized(lock) { finishThenSetAside(app, dir, file.name, Tag.CORRUPT, null, nowMs) }
        }.getOrElse { Outcome.Failed(it.javaClass.simpleName) }
    }

    /** Under [lock]. A pending step first, with its own name; then a new set-aside of whatever is still live. */
    internal fun finishThenSetAside(app: Context, dir: File, fileName: String, tag: Tag, version: Int?, nowMs: Long): Outcome {
        val pending = resolveLocked(app, dir, fileName, nowMs)
        if (pending is Resolve.Held) return Outcome.Failed(pending.why)
        val names = AsideFiles.listing(dir) ?: return Outcome.Failed("folder unlistable")
        if (AsideFiles.live(names, fileName).isEmpty()) {
            // The pending step was this very set-aside, finished just now under its own name.
            val finished = (pending as Resolve.Clear).takeIf { it.finished == Op.SET_ASIDE }?.base
            return if (finished != null) Outcome.Done(finished) else Outcome.Failed("nothing to set aside")
        }
        return setAsideLocked(app, dir, names, fileName, AsideFiles.baseFor(fileName, tag, version, nowMs))
    }

    /** Under [lock]. Moves the live set of [fileName] to a free name based on [wanted]. */
    internal fun setAsideLocked(app: Context, dir: File, names: Set<String>, fileName: String, wanted: String): Outcome {
        val base = AsideFiles.freeBase(names, wanted) ?: return Outcome.Failed("no free name")
        if (!AsideFiles.writeJournal(dir, fileName, Op.SET_ASIDE, base)) line(app, SafeLine.of(LibraryLines.SCHEMA_ASIDE_DIR_SYNC, fileCode(fileName)))
        // A refused rename leaves the journal: the next resolve finishes the move with THIS base, never a new one.
        if (!AsideFiles.move(dir, fileName, base, Op.SET_ASIDE)) return Outcome.Failed("rename refused")
        if (!AsideFiles.removeOwn(AsideFiles.journalFile(dir, fileName))) line(app, SafeLine.of(LibraryLines.SCHEMA_ASIDE_JOURNAL_KEPT, fileCode(fileName)))
        return Outcome.Done(base)
    }

    /**
     * Finishes a step an earlier process (or an earlier failed try) started. Called by [SchemaGuard] before it reads [db], under the
     * guard's lock; never opens a database. With [performRequests] (only the FIRST read of a process, before any Room open is
     * possible), a restore the user asked for while the database was open is carried out now ([DataRestore]).
     */
    internal fun resolvePending(context: Context, db: SchemaGuard.Db, performRequests: Boolean, nowMs: Long = System.currentTimeMillis()): Resolve {
        val app = context.applicationContext
        val dir = app.getDatabasePath(db.fileName).parentFile ?: return Resolve.Clear()
        return synchronized(lock) {
            val resolved = resolveLocked(app, dir, db.fileName, nowMs)
            if (resolved is Resolve.Clear && performRequests) DataRestore.performRequestLocked(app, dir, db, nowMs) ?: resolved else resolved
        }
    }

    /** Under [lock]. */
    internal fun resolveLocked(app: Context, dir: File, fileName: String, nowMs: Long): Resolve {
        val names = AsideFiles.listing(dir) ?: return held(app, fileName, "folder unlistable")
        return when (val journal = AsideFiles.readJournal(dir, names, fileName)) {
            is Journal.Valid -> finishFromJournal(app, dir, fileName, journal)
            is Journal.Broken -> fromFilesPresent(app, dir, names, fileName, journal.why, nowMs)
            Journal.Absent -> {
                val live = AsideFiles.live(names, fileName)
                // No journal, no live main file, but a live -wal/-shm/-journal: no step of ours explains it. Never open beside it.
                if ("" !in live && live.isNotEmpty()) held(app, fileName, "leftover companion") else Resolve.Clear()
            }
        }
    }

    private fun finishFromJournal(app: Context, dir: File, fileName: String, journal: Journal.Valid): Resolve {
        if (!AsideFiles.move(dir, fileName, journal.base, journal.op)) return held(app, fileName, "step could not finish")
        if (journal.op == Op.RESTORE) AsideFiles.removeOwn(AsideFiles.requestFile(dir, fileName))
        if (journal.op == Op.SET_ASIDE) tellIfDamaged(app, fileName, journal.base)
        if (!AsideFiles.removeOwn(AsideFiles.journalFile(dir, fileName))) line(app, SafeLine.of(LibraryLines.SCHEMA_ASIDE_JOURNAL_KEPT, fileCode(fileName)))
        line(app, SafeLine.of(LibraryLines.SCHEMA_SET_ASIDE_FINISHED, fileCode(fileName), Arg.code(journal.op)))
        return Resolve.Clear(journal.op, journal.base)
    }

    /**
     * The journal exists but cannot be read whole (a power cut before it reached the disk). The files decide:
     * - the live main file is present: a set-aside moves it first and a restore moves it last, so no move is half done;
     * - no live file at all: the set-aside finished (or the restore never began);
     * - no live main file but a live companion: it belongs to exactly one set that lacks that companion, and moving it there either
     *   finishes the set-aside or undoes the restore. Zero or several such sets: HELD, nothing moved.
     * The unreadable journal is renamed aside (kept for a report) once the state is clear.
     */
    private fun fromFilesPresent(app: Context, dir: File, names: Set<String>, fileName: String, why: String, nowMs: Long): Resolve {
        val live = AsideFiles.live(names, fileName)
        if ("" !in live && live.isNotEmpty()) {
            val owners = AsideFiles.sets(names, fileName).filter { set -> live.none { "${set.base}$it" in names } }
            if (owners.size != 1) return held(app, fileName, "unreadable journal, $why")
            if (!AsideFiles.move(dir, fileName, owners.single().base, Op.SET_ASIDE)) return held(app, fileName, "unreadable journal, move refused")
            tellIfDamaged(app, fileName, owners.single().base)
        }
        if (!AsideFiles.retireJournal(dir, fileName, nowMs)) return held(app, fileName, "unreadable journal kept")
        line(app, SafeLine.of(LibraryLines.SCHEMA_SET_ASIDE_FINISHED, fileCode(fileName), DataReasonArg.word(LibraryLines.DR_FROM_FILES_PRESENT)))
        return Resolve.Clear()
    }

    /**
     * A damaged-file set-aside finished by a LATER read (the first try was interrupted): the user is told exactly as if it had
     * finished at once (r2 M1: never a silent new library).
     */
    private fun tellIfDamaged(app: Context, fileName: String, base: String) {
        val set = AsideFiles.sets(setOf(base), fileName).firstOrNull() ?: return
        if (set.tag == Tag.CORRUPT) runCatching { DataRestore.markCorruptUntold(app, base) }
    }

    /** Every set-aside file of [db] (all companions). */
    fun asideFiles(context: Context, db: SchemaGuard.Db): List<File> {
        val dir = context.applicationContext.getDatabasePath(db.fileName).parentFile ?: return emptyList()
        val names = AsideFiles.listing(dir).orEmpty()
        val bases = AsideFiles.sets(names, db.fileName).map { it.base }
        return names.filter { n -> bases.any { b -> AsideFiles.SUFFIXES.any { n == "$b$it" } } }.sorted().map { File(dir, it) }
    }

    /** The base a set-aside of [db] found at [found] would be given at [nowMs] (before a free-name suffix). */
    internal fun asideBaseFor(db: SchemaGuard.Db, found: Int, nowMs: Long): String = AsideFiles.baseFor(db.fileName, Tag.NEWER, found, nowMs)

    /** For tests that build the state a process death leaves. */
    internal fun writeJournal(context: Context, db: SchemaGuard.Db, asideBase: String) {
        val dir = context.applicationContext.getDatabasePath(db.fileName).parentFile!!
        AsideFiles.writeJournal(dir, db.fileName, Op.SET_ASIDE, asideBase)
    }

    private fun held(app: Context, fileName: String, why: String): Resolve.Held {
        line(app, SafeLine.of(LibraryLines.SCHEMA_HELD, fileCode(fileName), DataReasonArg.of(why)))
        return Resolve.Held(why)
    }

    private fun refused(app: Context, fileName: String, reason: String): Outcome.Failed {
        line(app, SafeLine.of(LibraryLines.SCHEMA_SET_ASIDE_REFUSED, fileCode(fileName), DataReasonArg.of(reason)))
        return Outcome.Failed(reason)
    }

    /** The database as a fixed code, never its path. */
    internal fun fileCode(fileName: String): Arg =
        SchemaGuard.Db.entries.firstOrNull { it.fileName == fileName }?.let { Arg.code(it) } ?: DataReasonArg.word(LibraryLines.DR_ANOTHER_DATABASE)

    internal fun line(app: Context, line: SafeLine) {
        runCatching { CallEndLog.record(app, line) }
    }
}
