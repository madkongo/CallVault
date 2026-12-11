/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import android.database.DatabaseErrorHandler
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
 * | present | the open or the read throws (corrupt, locked, an unreadable -shm) | UNKNOWN, then [settle] opens it for real |
 * | a set-aside or restore was interrupted and cannot be finished or undone safely | HELD: refused like NEWER (r2 M2) |
 *
 * The pre-read NEVER deletes (r2 H1, Q39): a "read-only" open still deletes a file SQLite calls corrupt through the default
 * DatabaseErrorHandler, so it passes a handler that does nothing. UNKNOWN is closed exactly by [settle] (r2 M3): each entry (both
 * activities' gate, the worker factory, the app start) opens such a database once on IO before it decides. A file that really is
 * newer then meets the open-time backstop ([GuardedOpenHelperFactory]): SQLite's own `onDowngrade(old, new)` marks it NEWER
 * ([markNewer]); a file Android calls damaged is set aside, not deleted; any other failure HOLDS it. Nothing is guessed.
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
        /** [notADatabase]: the file's first bytes are not an SQLite header at all, so any open would report it damaged. */
        data class Unknown(val cause: String, val error: Class<out Throwable>? = null, val notADatabase: Boolean = false) : Verdict
        /** Refused until the files are made consistent ([DataSetAside]) or an open can succeed. */
        data class Held(val why: String) : Verdict

        /** NEWER and HELD both keep every component away from the database. */
        val isRefused: Boolean get() = this is Newer || this is Held
    }

    private val lock = Any()

    @Volatile
    private var verdicts: Map<Db, Verdict>? = null

    /** Test seam: answers for [readFile] (null = the real read). Never set in production. */
    @Volatile
    internal var readOverride: ((Db, File) -> Verdict?)? = null

    /** The databases [settle] already opened for real in this process (once each). */
    private val settled = java.util.concurrent.ConcurrentHashMap.newKeySet<Db>()

    /** The pre-read never deletes: SQLite's "corrupt" report on this handle does nothing (r2 H1, Q39). */
    private val KEEP = DatabaseErrorHandler { /* keep the file: the guard only reads */ }

    fun verdict(context: Context, db: Db): Verdict = all(context).getValue(db)

    /** Every database this build cannot read, with what it found. Empty when all are usable. */
    fun newer(context: Context): Map<Db, Verdict.Newer> =
        all(context).mapNotNull { (db, v) -> (v as? Verdict.Newer)?.let { db to it } }.toMap()

    fun newerAny(context: Context): Boolean = all(context).values.any { it is Verdict.Newer }

    fun isNewer(context: Context, db: Db): Boolean = verdict(context, db) is Verdict.Newer

    /** Every database refused now (NEWER or HELD). */
    fun refused(context: Context): Map<Db, Verdict> = all(context).filterValues { it.isRefused }

    fun refusedAny(context: Context): Boolean = all(context).values.any { it.isRefused }

    fun isRefused(context: Context, db: Db): Boolean = verdict(context, db).isRefused

    /** Called by each database's `get()` before anything else: a NEWER or HELD file is refused before Room is built. */
    fun requireUsable(context: Context, db: Db) {
        when (val v = verdict(context, db)) {
            is Verdict.Newer -> throw DataFromNewerAppException(db, v.found, v.expected)
            is Verdict.Held -> throw DataHeldException(db, v.why)
            else -> Unit
        }
    }

    /**
     * r2 M3: a database the pre-read could not judge (UNKNOWN) is opened for real, once per process, on the caller's thread (always
     * IO: the gate, the worker factory, the app start). The open is exact: a newer file is refused by SQLite's own downgrade
     * comparison (the backstop marks it NEWER), a damaged one is set aside by the corruption handler (never deleted), and any other
     * failure HOLDS the database, so no screen or worker ever meets it. A good open makes the verdict OK. Never throws.
     */
    fun settle(context: Context) {
        val app = context.applicationContext
        val unknown = all(app).filterValues { it is Verdict.Unknown }.keys
        for (db in unknown) {
            if (!settled.add(db)) continue
            val failure = runCatching { openForReal(app, db) }.exceptionOrNull()
            val outcome = synchronized(lock) {
                val current = verdicts ?: return@synchronized null
                when {
                    current[db] !is Verdict.Unknown -> null // the backstop (NEWER) or the corruption handler (HELD) decided already
                    failure == null -> { verdicts = current + (db to Verdict.Ok); "OK" }
                    else -> { verdicts = current + (db to Verdict.Held("open failed")); "held" }
                }
            }
            line(app, SafeLine.of(LibraryLines.SCHEMA_SETTLED, Arg.code(db), DataReasonArg.of(outcome ?: (verdict(app, db).javaClass.simpleName))))
            if (outcome == "held") {
                line(app, SafeLine.of(LibraryLines.SCHEMA_HELD, Arg.code(db), failure?.let { Arg.cls(it) } ?: DataReasonArg.word(LibraryLines.DR_OPEN_FAILED)))
                told(app, db, Verdict.Held("open failed"), atOpen = true)
            }
            if (outcome == "OK") told(app, db, Verdict.Ok, atOpen = true)
        }
    }

    private fun openForReal(app: Context, db: Db) {
        when (db) {
            Db.RECORDINGS -> RecordingDatabase.get(app).openHelper.writableDatabase
            Db.TRANSCRIPTS -> TranscriptDatabase.get(app).openHelper.writableDatabase
        }
    }

    /** The corruption handler could not set a damaged file aside: refuse it for the rest of the process (never delete it). */
    internal fun markHeld(context: Context, db: Db, why: String) {
        synchronized(lock) {
            val current = verdicts ?: compute(context.applicationContext, atProcessStart = true)
            verdicts = current + (db to Verdict.Held(why))
        }
        line(context.applicationContext, SafeLine.of(LibraryLines.SCHEMA_HELD, Arg.code(db), DataReasonArg.of(why)))
        told(context.applicationContext, db, Verdict.Held(why), atOpen = true)
    }

    /** The open-time backstop saw `old > new` (r2 M5-1): the verdict becomes NEWER for the rest of the process. */
    internal fun markNewer(context: Context, db: Db, found: Int, expected: Int) {
        val newer = Verdict.Newer(found, expected)
        val changed = synchronized(lock) {
            val current = verdicts ?: compute(context.applicationContext, atProcessStart = true)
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

    /**
     * After a set-aside or a restore ([DataSetAside], [DataRestore]): the files of [db] are read again, exactly as at process start
     * but without carrying out a staged restore (Room may be open now). A step that is still pending is finished or HOLDS the file.
     */
    internal fun recheck(context: Context, db: Db) {
        val app = context.applicationContext
        val v = synchronized(lock) {
            val current = verdicts ?: compute(app, atProcessStart = true)
            val fresh = computeOne(app, db, atProcessStart = false)
            verdicts = current + (db to fresh)
            fresh
        }
        settled.remove(db)
        told(app, db, v, atOpen = false)
    }

    /**
     * The check of one file. Never writes, NEVER deletes (r2 H1). In the common case it opens nothing at all: the version is read
     * from the file's own 100-byte header (`user_version` at offset 60, big-endian), which is exact when no -wal or -journal holds
     * newer pages. Only when one does is SQLite asked, read-only, with a do-nothing error handler (a "read-only" open still deletes
     * a file it calls corrupt through the default handler; and on a WAL file it may create a missing -shm, never change one's data).
     * A file whose first bytes are not an SQLite header is UNKNOWN with [Verdict.Unknown.notADatabase]; an empty file is SQLite's
     * empty database.
     */
    internal fun readFile(file: File, expected: Int): Verdict {
        // A listing, not File.exists(): one directory read, and no stat call the document-file guard would have to vet.
        val dir = file.parentFile ?: return Verdict.Unknown("no folder")
        val names = AsideFiles.listing(dir) ?: return Verdict.Unknown("folder unlistable")
        if (file.name !in names) return Verdict.Ok
        val header = try {
            readHeader(file)
        } catch (e: Exception) {
            return Verdict.Unknown(e.javaClass.simpleName, e.javaClass)
        }
        val pagesElsewhere = listOf("-wal", "-journal").any { "${file.name}$it" in names && File(dir, file.name + it).length() > 0L }
        if (header.isEmpty() && !pagesElsewhere) return Verdict.Ok
        if (header.isNotEmpty() && (header.size < HEADER_SIZE || !header.copyOfRange(0, MAGIC.size).contentEquals(MAGIC))) {
            return Verdict.Unknown("not a database", notADatabase = true)
        }
        if (!pagesElsewhere) {
            val found = java.nio.ByteBuffer.wrap(header, USER_VERSION_AT, 4).int
            return if (found > expected) Verdict.Newer(found, expected) else Verdict.Ok
        }
        return try {
            val found = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY, KEEP).use { it.version }
            if (found > expected) Verdict.Newer(found, expected) else Verdict.Ok
        } catch (e: Exception) {
            Verdict.Unknown(e.javaClass.simpleName, e.javaClass)
        }
    }

    private val MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
    private const val HEADER_SIZE = 100
    private const val USER_VERSION_AT = 60

    /** Up to the first [HEADER_SIZE] bytes of [file] (empty for an empty file). A plain read: nothing is opened for writing. */
    private fun readHeader(file: File): ByteArray = java.io.FileInputStream(file).use { input ->
        val buf = ByteArray(HEADER_SIZE)
        var n = 0
        while (n < HEADER_SIZE) {
            val r = input.read(buf, n, HEADER_SIZE - n)
            if (r < 0) break
            n += r
        }
        buf.copyOf(n)
    }

    private fun all(context: Context): Map<Db, Verdict> {
        verdicts?.let { return it }
        val app = context.applicationContext
        val computed = synchronized(lock) {
            verdicts?.let { return it }
            compute(app, atProcessStart = true).also { verdicts = it }
        }
        computed.forEach { (db, v) -> told(app, db, v, atOpen = false) }
        return computed
    }

    /** Under [lock]. A pending step is finished first; then one read per database. */
    private fun compute(app: Context, atProcessStart: Boolean): Map<Db, Verdict> =
        Db.entries.associateWith { db -> computeOne(app, db, atProcessStart) }

    /**
     * Under [lock]. A step that cannot be finished, or a finisher that throws, HOLDS the database (r2 M2: fail closed); the file is
     * read only when its files are consistent. [atProcessStart]: no Room instance can exist yet, so a staged restore may run.
     */
    private fun computeOne(app: Context, db: Db, atProcessStart: Boolean): Verdict {
        val pending = runCatching { DataSetAside.resolvePending(app, db, performRequests = atProcessStart) }
            .getOrElse { DataSetAside.Resolve.Held(it.javaClass.simpleName) }
        if (pending is DataSetAside.Resolve.Held) return Verdict.Held(pending.why)
        val file = app.getDatabasePath(db.fileName)
        val read = readOverride?.invoke(db, file) ?: readFile(file, db.expected)
        if (read !is Verdict.Unknown || !read.notADatabase) return read
        // r2 M1: not an SQLite file at all, so Room's open could only report it damaged, and the framework's open path does not
        // keep its companions. It is set aside HERE, before anything opens it (all of its files, byte for byte), and the user is
        // told; when that cannot be done it is HELD, never opened.
        return if (CorruptionSetAside.setAsideFile(app, db, file)) Verdict.Ok else Verdict.Held("damaged, not set aside")
    }

    /**
     * One line per verdict per process, and the notices: NEWER on 4744; HELD on 4750, once until it is no longer held (r3, general
     * r2 L2: transcription, the catalog and Drive copies wait meanwhile, so it is told outside the app too); OK withdraws a HELD
     * notice of that database. Off the lock. Never throws.
     */
    private fun told(app: Context, db: Db, v: Verdict, atOpen: Boolean) {
        when (v) {
            is Verdict.Newer -> {
                line(app, SafeLine.of(if (atOpen) LibraryLines.SCHEMA_NEWER_AT_OPEN else LibraryLines.SCHEMA_NEWER, Arg.code(db), Arg.count(v.found), Arg.count(v.expected)))
                runCatching { NewerDataNotice.postOnce(app, db, v.found) }
            }
            is Verdict.Unknown -> line(app, SafeLine.of(LibraryLines.SCHEMA_UNREADABLE, Arg.code(db), v.error?.let { Arg.cls(it.kotlin) } ?: DataReasonArg.of(v.cause)))
            // The cause was logged where it was found (DataSetAside, markHeld, settle).
            is Verdict.Held -> runCatching { NewerDataNotice.postHeld(app, db) }
            Verdict.Ok -> runCatching { NewerDataNotice.clearHeld(app, db, untoldCorrupt = DataRestore.untoldCorrupt(app).isNotEmpty()) }
        }
    }

    private fun line(app: Context, line: SafeLine) {
        runCatching { CallEndLog.record(app, line) }
    }

    internal fun resetForTest() {
        synchronized(lock) { verdicts = null }
        settled.clear()
        readOverride = null
        AsideFiles.renameOverride = null
    }
}

/**
 * A database file was written by a newer CallVault than this one (see [SchemaGuard]). Thrown before Room opens anything, so the
 * file is unchanged. The message names only the file and two versions.
 */
class DataFromNewerAppException(val db: SchemaGuard.Db, val found: Int, val expected: Int) :
    IllegalStateException("${db.fileName} is at version $found, newer than this build's $expected")

/**
 * A database is HELD (see [SchemaGuard]): an interrupted set-aside or restore could not be finished safely, or it could not be opened
 * at all. Thrown before Room opens anything, so the files are unchanged. The message names only the file and a fixed reason.
 */
class DataHeldException(val db: SchemaGuard.Db, val why: String) :
    IllegalStateException("${db.fileName} is held: $why")
