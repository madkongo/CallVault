/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.NewerDataNotice
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LogKeyed
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.io.File

/**
 * Newer data than this build (G17-C, design W3-G17 §14.1 N1, design review r2 M5-1, BabApps #447).
 *
 * An older build installed over a newer one finds database files written by a schema it does not know. Room then has two answers,
 * both wrong: with a destructive fallback it drops every table (the user's notes, merges and pending deletes, for good), and without
 * one it throws at the first query and crashes whatever asked. This guard is the third answer: it reads each file's `user_version`
 * READ-ONLY before Room is built, and a file newer than this build is refused with a typed [DataFromNewerAppException]. The file is
 * never opened for writing, so nothing in it changes; the newer build opens it again intact.
 *
 * | file | read-only `user_version` | verdict |
 * |---|---|---|
 * | none | - | OK (Room creates it) |
 * | present | <= this build's version | OK (Room migrates up) |
 * | present | > this build's version | NEWER: `get()` throws before `Room.databaseBuilder` |
 * | present | the open or the read throws (corrupt, locked, an unreadable -shm) | UNKNOWN: Room as today |
 *
 * UNKNOWN on a file that really is newer is closed exactly by the open-time backstop ([GuardedOpenHelperFactory]): SQLite's own
 * `onDowngrade(old, new)` marks the verdict NEWER ([markNewer]) and throws the same exception, so nothing is guessed.
 *
 * One verdict per database per process, computed on the first ask under ONE lock for both databases (r2 L5-1) and held as an
 * immutable map. The read is one file open per database per process, inside the first `get()`, where Room's own open happens
 * anyway; the app primes it at start on IO, and both activities read it on IO before they draw. A set-aside the user asked for
 * ([DataSetAside]) is finished BEFORE the read, so an interrupted rename never shows a half-moved database to anyone.
 */
object SchemaGuard {

    /** The two databases, with the version THIS build reads. */
    enum class Db(val fileName: String, val expected: Int) : LogKeyed {
        RECORDINGS("recordings.db", RecordingDatabase.SCHEMA_VERSION),
        TRANSCRIPTS("transcripts.db", TranscriptDatabase.SCHEMA_VERSION);

        override val logKey: String get() = fileName
    }

    sealed interface Verdict {
        data object Ok : Verdict
        data class Newer(val found: Int, val expected: Int) : Verdict
        data class Unknown(val cause: String, val error: Class<out Throwable>? = null) : Verdict
    }

    private val lock = Any()

    @Volatile
    private var verdicts: Map<Db, Verdict>? = null

    /** Test seam: answers for [readFile] (null = the real read). Never set in production. */
    @Volatile
    internal var readOverride: ((Db, File) -> Verdict?)? = null

    fun verdict(context: Context, db: Db): Verdict = all(context).getValue(db)

    /** Every database this build cannot read, with what it found. Empty when all are usable. */
    fun newer(context: Context): Map<Db, Verdict.Newer> =
        all(context).mapNotNull { (db, v) -> (v as? Verdict.Newer)?.let { db to it } }.toMap()

    fun newerAny(context: Context): Boolean = all(context).values.any { it is Verdict.Newer }

    fun isNewer(context: Context, db: Db): Boolean = verdict(context, db) is Verdict.Newer

    /** Called by each database's `get()` before anything else: a NEWER file is refused before Room is built. */
    fun requireUsable(context: Context, db: Db) {
        val v = verdict(context, db)
        if (v is Verdict.Newer) throw DataFromNewerAppException(db, v.found, v.expected)
    }

    /** The open-time backstop saw `old > new` (r2 M5-1): the verdict becomes NEWER for the rest of the process. */
    internal fun markNewer(context: Context, db: Db, found: Int, expected: Int) {
        val newer = Verdict.Newer(found, expected)
        val changed = synchronized(lock) {
            val current = verdicts ?: compute(context.applicationContext)
            if (current[db] == newer) {
                verdicts = current
                false
            } else {
                verdicts = current + (db to newer)
                true
            }
        }
        if (changed) told(context.applicationContext, db, newer, atOpen = true)
    }

    /** After the user's set-aside ([DataSetAside]): the file is gone from its name, so the next open creates a new one. */
    internal fun forget(db: Db) {
        synchronized(lock) {
            verdicts = verdicts?.let { it + (db to Verdict.Ok) }
        }
    }

    /**
     * The read-only check of one file. Never creates, never writes: a missing file is OK without opening anything, and the handle is
     * closed in `finally` (by `use`).
     */
    internal fun readFile(file: File, expected: Int): Verdict {
        // A listing, not File.exists(): one directory read, and no stat call the document-file guard would have to vet.
        if (file.parentFile?.list()?.contains(file.name) != true) return Verdict.Ok
        return try {
            val found = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { it.version }
            if (found > expected) Verdict.Newer(found, expected) else Verdict.Ok
        } catch (e: Exception) {
            Verdict.Unknown(e.javaClass.simpleName, e.javaClass)
        }
    }

    private fun all(context: Context): Map<Db, Verdict> {
        verdicts?.let { return it }
        val app = context.applicationContext
        val computed = synchronized(lock) {
            verdicts?.let { return it }
            compute(app).also { verdicts = it }
        }
        computed.forEach { (db, v) -> if (v !is Verdict.Ok) told(app, db, v, atOpen = false) }
        return computed
    }

    /** Under [lock]. A pending set-aside is finished first; then one read per database. */
    private fun compute(app: Context): Map<Db, Verdict> = Db.entries.associateWith { db ->
        runCatching { DataSetAside.finishPending(app, db) }
            .onFailure { line(app, SafeLine.of(LibraryLines.SCHEMA_SET_ASIDE_REFUSED, Arg.code(db), Arg.cls(it))) }
        val file = app.getDatabasePath(db.fileName)
        readOverride?.invoke(db, file) ?: readFile(file, db.expected)
    }

    /** One line per verdict per process, and the one notice for NEWER. Off the lock. Never throws. */
    private fun told(app: Context, db: Db, v: Verdict, atOpen: Boolean) {
        when (v) {
            is Verdict.Newer -> {
                line(app, SafeLine.of(if (atOpen) LibraryLines.SCHEMA_NEWER_AT_OPEN else LibraryLines.SCHEMA_NEWER, Arg.code(db), Arg.count(v.found), Arg.count(v.expected)))
                runCatching { NewerDataNotice.postOnce(app, db, v.found) }
            }
            is Verdict.Unknown -> line(app, SafeLine.of(LibraryLines.SCHEMA_UNREADABLE, Arg.code(db), v.error?.let { Arg.cls(it.kotlin) } ?: Arg.skeleton(v.cause)))
            Verdict.Ok -> Unit
        }
    }

    private fun line(app: Context, line: SafeLine) {
        runCatching { CallEndLog.record(app, line) }
    }

    internal fun resetForTest() {
        synchronized(lock) { verdicts = null }
        readOverride = null
    }
}

/**
 * A database file was written by a newer CallVault than this one (see [SchemaGuard]). Thrown before Room opens anything, so the
 * file is unchanged. The message names only the file and two versions.
 */
class DataFromNewerAppException(val db: SchemaGuard.Db, val found: Int, val expected: Int) :
    IllegalStateException("${db.fileName} is at version $found, newer than this build's $expected")
