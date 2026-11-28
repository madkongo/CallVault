/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * "Put this data aside and start a new library" (G17-C, design review r2 M5-2, carry "no permanent lock-out"): the user's own way
 * out when the newer CallVault that wrote the data cannot be had again (a deleted test build, a tester's APK).
 *
 * It RENAMES the database and its companions (`-wal`, `-shm`, `-journal`) to `<db>.newer-v<found>-<time>` (plus the same suffix).
 * Nothing is deleted and nothing is overwritten: a taken name gets a `-2`, `-3` ... instead. Room then creates a new database, and the
 * catalog is listed again from the folders (CatalogSeed: a new recordings.db has no seed state). Only a user tap reaches this, and
 * only for a database [SchemaGuard] reads as NEWER: an older or unreadable file is never set aside.
 *
 * Crash safety: a journal (`<db>.set-aside-pending`, holding the target name, written atomically) goes down BEFORE the first
 * rename and is removed after the last one. [finishPending], which [SchemaGuard] runs before it reads a file, completes a set-aside a
 * process death interrupted, so no open ever pairs a new database with an old `-wal` (SQLite would discard those frames) or the old
 * database with a missing `-wal`.
 *
 * Getting the data back needs a newer build that offers to restore a set-aside file (a follow-up, not in 2.5.2). Until then the
 * files stay in the app's private storage, which only clearing CallVault's storage or uninstalling it removes.
 */
object DataSetAside {

    sealed interface Outcome {
        data class Done(val asideBase: String) : Outcome
        data class Failed(val reason: String) : Outcome
    }

    const val JOURNAL_SUFFIX = ".set-aside-pending"

    /** The main file first, so the guard can never read a database whose companions already moved. */
    private val SUFFIXES = listOf("", "-wal", "-shm", "-journal")

    private val lock = Any()

    /**
     * Sets [db] aside, if and only if the guard reads it as NEWER. Never throws. The guard is asked BEFORE this object's lock and told
     * AFTER it, so the two locks are never taken in the opposite order to [SchemaGuard]'s own (its read runs [finishPending] under its
     * lock).
     */
    fun setAside(context: Context, db: SchemaGuard.Db, nowMs: Long = System.currentTimeMillis()): Outcome {
        val app = context.applicationContext
        val newer = runCatching { SchemaGuard.newer(app)[db] }.getOrNull()
        val outcome = if (newer == null) Outcome.Failed("not newer") else synchronized(lock) { setAsideLocked(app, db, newer.found, nowMs) }
        when (outcome) {
            is Outcome.Done -> {
                SchemaGuard.forget(db)
                line(app, SafeLine.of(LibraryLines.SCHEMA_SET_ASIDE, Arg.code(db), Arg.count(newer?.found ?: -1)))
            }
            is Outcome.Failed -> line(app, SafeLine.of(LibraryLines.SCHEMA_SET_ASIDE_REFUSED, Arg.code(db), Arg.skeleton(outcome.reason)))
        }
        return outcome
    }

    private fun setAsideLocked(app: Context, db: SchemaGuard.Db, found: Int, nowMs: Long): Outcome {
        val dir = app.getDatabasePath(db.fileName).parentFile ?: return Outcome.Failed("no database folder")
        val base = freeBase(dir, asideBaseFor(db, found, nowMs)) ?: return Outcome.Failed("no free name")
        return try {
            writeJournal(app, db, base)
            if (!renameRemaining(dir, db, base)) return Outcome.Failed("rename refused")
            journal(app, db).delete()
            Outcome.Done(base)
        } catch (e: Exception) {
            Outcome.Failed(e.javaClass.simpleName)
        }
    }

    /**
     * Completes a set-aside an earlier process started and did not finish. Returns whether there was one. Called by [SchemaGuard]
     * before it reads [db], under its lock; never opens a database.
     */
    fun finishPending(context: Context, db: SchemaGuard.Db): Boolean {
        val app = context.applicationContext
        val journal = journal(app, db)
        val names = journal.parentFile?.list().orEmpty()
        if (journal.name !in names) return false
        val base = journal.readText().trim()
        if (!base.startsWith("${db.fileName}.newer-v")) {
            line(app, SafeLine.of(LibraryLines.SCHEMA_SET_ASIDE_REFUSED, Arg.code(db), Arg.skeleton("unreadable journal")))
            return false
        }
        val dir = journal.parentFile ?: return false
        val done = synchronized(lock) { renameRemaining(dir, db, base) }
        if (done) {
            journal.delete()
            line(app, SafeLine.of(LibraryLines.SCHEMA_SET_ASIDE_FINISHED, Arg.code(db)))
        }
        return done
    }

    /** Every set-aside file of [db] (all companions), for the card's and a later restore's use. */
    fun asideFiles(context: Context, db: SchemaGuard.Db): List<File> {
        val dir = context.applicationContext.getDatabasePath(db.fileName).parentFile ?: return emptyList()
        return dir.listFiles().orEmpty()
            .filter { it.name.startsWith("${db.fileName}.newer-v") && !it.name.endsWith(JOURNAL_SUFFIX) }
            .sortedBy { it.name }
    }

    internal fun asideBaseFor(db: SchemaGuard.Db, found: Int, nowMs: Long): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(nowMs))
        return "${db.fileName}.newer-v$found-$stamp"
    }

    /** Writes the journal atomically: a temporary file renamed over nothing (a leftover journal means a set-aside is pending). */
    internal fun writeJournal(context: Context, db: SchemaGuard.Db, asideBase: String) {
        val journal = journal(context.applicationContext, db)
        val tmp = File(journal.parentFile, journal.name + ".tmp")
        tmp.writeText(asideBase)
        if (!tmp.renameTo(journal)) throw IllegalStateException("journal not written")
    }

    private fun journal(app: Context, db: SchemaGuard.Db): File =
        File(app.getDatabasePath(db.fileName).parentFile, db.fileName + JOURNAL_SUFFIX)

    /** The first of `base`, `base-2`, `base-3` ... that no file (with any companion suffix) holds yet. */
    private fun freeBase(dir: File, base: String): String? {
        val names = dir.list().orEmpty().toSet()
        return (1..MAX_NAME_TRIES).asSequence()
            .map { if (it == 1) base else "$base-$it" }
            .firstOrNull { candidate -> SUFFIXES.none { "$candidate$it" in names } }
    }

    /** Renames each companion still under its live name to `base + suffix`. Never over an existing file. True when none is left. */
    private fun renameRemaining(dir: File, db: SchemaGuard.Db, base: String): Boolean {
        for (suffix in SUFFIXES) {
            val names = dir.list().orEmpty().toSet()
            val from = db.fileName + suffix
            if (from !in names) continue
            if ("$base$suffix" in names) return false
            if (!File(dir, from).renameTo(File(dir, "$base$suffix"))) return false
        }
        return true
    }

    private fun line(app: Context, line: SafeLine) {
        runCatching { CallEndLog.record(app, line) }
    }

    private const val MAX_NAME_TRIES = 50
}
