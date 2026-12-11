/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import com.baba.callvault.data.AsideFiles.AsideSet
import com.baba.callvault.data.AsideFiles.Op
import com.baba.callvault.data.AsideFiles.Tag
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.io.File

/**
 * "Bring back the data put aside on <date>" (G17-C r2, the restore path). A build that can read a set-aside database offers it at
 * start (the start-screen card), and brings it back by RENAMING the set to the live names: main file LAST, so an interruption
 * always leaves the live main file absent and [DataSetAside.resolvePending] finishes or undoes it. Nothing is ever deleted or
 * overwritten: a library in use is never replaced, it is set aside first (tag `replaced`), and only when the user asked for that.
 *
 * Room must not have the database open while its files move. When it is closed, the restore runs at once, under the database's own
 * lock so nothing can open it meanwhile. When it is open, the restore is written down (a request file, flushed to the disk) and is
 * carried out by the guard's FIRST read of the next process, before anything can open the database.
 */
object DataRestore {

    sealed interface Outcome {
        data object Done : Outcome
        /** Room has the database open: it comes back when CallVault next starts. */
        data object Staged : Outcome
        /** A library is in use and the caller did not allow setting it aside first. Nothing moved. */
        data object CurrentInTheWay : Outcome
        data class Failed(val reason: String) : Outcome
    }

    /** One set the user can bring back, as the card shows it. */
    data class Offer(val db: SchemaGuard.Db, val base: String, val stampMs: Long?, val corrupt: Boolean)

    private const val PREFS = "schema_guard"
    private const val KEY_DISMISSED = "aside_offer_dismissed"
    private const val KEY_CORRUPT_UNTOLD = "corrupt_untold"

    /**
     * Every set this build can read: its main file is present and reads (read-only, never deleting) at or below this build's version,
     * or it cannot be read and its name does not say it is newer (a set Android called damaged may have been a false report).
     */
    fun offers(context: Context, dismissedToo: Boolean = false): List<Offer> {
        val app = context.applicationContext
        val dismissed = if (dismissedToo) emptySet() else prefs(app).getStringSet(KEY_DISMISSED, emptySet()).orEmpty()
        return SchemaGuard.Db.entries.flatMap { db ->
            val dir = app.getDatabasePath(db.fileName).parentFile ?: return@flatMap emptyList()
            val names = AsideFiles.listing(dir) ?: return@flatMap emptyList()
            AsideFiles.sets(names, db.fileName)
                .filter { readable(dir, db, it) && dismissKey(app, it.base) !in dismissed }
                .map { Offer(db, it.base, it.stampMs, it.tag == Tag.CORRUPT) }
        }
    }

    /**
     * The databases with a restore written down for the next start ([Outcome.Staged]): a request file that reads whole and names a
     * set still present. A request that cannot be read is not counted (the next start drops it, and nothing moves).
     */
    fun staged(context: Context): Set<SchemaGuard.Db> {
        val app = context.applicationContext
        return SchemaGuard.Db.entries.filter { db ->
            val dir = app.getDatabasePath(db.fileName).parentFile ?: return@filter false
            val names = AsideFiles.listing(dir) ?: return@filter false
            val base = AsideFiles.readRequest(dir, names, db.fileName)
            base != null && base != AsideFiles.BROKEN && base in names
        }.toSet()
    }

    /** Sets Android reported damaged and set aside, that the user has not been shown yet. */
    fun untoldCorrupt(context: Context): Set<String> = prefs(context.applicationContext).getStringSet(KEY_CORRUPT_UNTOLD, emptySet()).orEmpty()

    internal fun markCorruptUntold(context: Context, base: String) {
        val p = prefs(context.applicationContext)
        save(p.edit().putStringSet(KEY_CORRUPT_UNTOLD, untoldCorrupt(context) + base))
    }

    /** "Not now": these offers stay away until the next app version; the damaged-library notice counts as told. */
    fun dismiss(context: Context, offers: List<Offer>) {
        val app = context.applicationContext
        val p = prefs(app)
        val keys = p.getStringSet(KEY_DISMISSED, emptySet()).orEmpty() + offers.map { dismissKey(app, it.base) }
        save(p.edit().putStringSet(KEY_DISMISSED, keys).putStringSet(KEY_CORRUPT_UNTOLD, emptySet()))
    }

    /**
     * Brings [offer] back. A library in use is set aside first only with [setCurrentAsideFirst]; without it, a library in use is
     * never touched ([Outcome.CurrentInTheWay]). Never throws. Afterwards the guard reads the files again.
     */
    fun restore(context: Context, offer: Offer, setCurrentAsideFirst: Boolean, nowMs: Long = System.currentTimeMillis()): Outcome {
        val app = context.applicationContext
        val dir = app.getDatabasePath(offer.db.fileName).parentFile ?: return refused(app, offer.db, "no database folder")
        val outcome = runCatching {
            whileClosed(offer.db) { synchronized(DataSetAside.lock) { restoreLocked(app, dir, offer.db, offer.base, setCurrentAsideFirst, nowMs) } }
                ?: stage(app, dir, offer, setCurrentAsideFirst)
        }.getOrElse { Outcome.Failed(it.javaClass.simpleName) }
        SchemaGuard.recheck(app, offer.db)
        when (outcome) {
            Outcome.Done -> {
                DataSetAside.line(app, SafeLine.of(LibraryLines.SCHEMA_RESTORED, Arg.code(offer.db), DataReasonArg.word(LibraryLines.DR_NOW)))
                save(prefs(app).edit().putStringSet(KEY_CORRUPT_UNTOLD, untoldCorrupt(app) - offer.base))
            }
            Outcome.Staged -> DataSetAside.line(app, SafeLine.of(LibraryLines.SCHEMA_RESTORE_STAGED, Arg.code(offer.db)))
            Outcome.CurrentInTheWay -> refused(app, offer.db, "a library is in use")
            is Outcome.Failed -> refused(app, offer.db, outcome.reason)
        }
        return outcome
    }

    private fun stage(app: Context, dir: File, offer: Offer, setCurrentAsideFirst: Boolean): Outcome = synchronized(DataSetAside.lock) {
        val names = AsideFiles.listing(dir) ?: return@synchronized Outcome.Failed("folder unlistable")
        if (offer.base !in names) return@synchronized Outcome.Failed("set gone")
        if (!setCurrentAsideFirst && AsideFiles.live(names, offer.db.fileName).isNotEmpty()) return@synchronized Outcome.CurrentInTheWay
        AsideFiles.writeRequest(dir, offer.db.fileName, offer.base)
        Outcome.Staged
    }

    /**
     * The guard's first read of a process ([DataSetAside.resolvePending]): a request written while Room had the database open is
     * carried out now. Under [DataSetAside.lock]. Returns null when there is no request (or it is done), HELD when it cannot finish.
     */
    internal fun performRequestLocked(app: Context, dir: File, db: SchemaGuard.Db, nowMs: Long): DataSetAside.Resolve? {
        val names = AsideFiles.listing(dir) ?: return null
        val base = AsideFiles.readRequest(dir, names, db.fileName) ?: return null
        val request = AsideFiles.requestFile(dir, db.fileName)
        if (base == AsideFiles.BROKEN || base !in names) {
            // A request that cannot be read, or whose set is no longer there (brought back already): nothing to move. Our own file.
            AsideFiles.removeOwn(request)
            return null
        }
        return when (val outcome = restoreLocked(app, dir, db, base, setCurrentAsideFirst = true, nowMs = nowMs)) {
            Outcome.Done -> {
                DataSetAside.line(app, SafeLine.of(LibraryLines.SCHEMA_RESTORED, Arg.code(db), DataReasonArg.word(LibraryLines.DR_AT_START)))
                null
            }
            else -> {
                refused(app, db, (outcome as? Outcome.Failed)?.reason ?: "not done")
                null
            }
        }
    }

    /** Under the database's lock (or before any open) and [DataSetAside.lock]. */
    private fun restoreLocked(app: Context, dir: File, db: SchemaGuard.Db, base: String, setCurrentAsideFirst: Boolean, nowMs: Long): Outcome {
        if (DataSetAside.resolveLocked(app, dir, db.fileName, nowMs) is DataSetAside.Resolve.Held) return Outcome.Failed("a step is pending")
        var names = AsideFiles.listing(dir) ?: return Outcome.Failed("folder unlistable")
        val set = AsideFiles.sets(names, db.fileName).firstOrNull { it.base == base } ?: return Outcome.Failed("set gone")
        if (!readable(dir, db, set)) return Outcome.Failed("newer than this build")
        if (AsideFiles.live(names, db.fileName).isNotEmpty()) {
            if (!setCurrentAsideFirst) return Outcome.CurrentInTheWay
            val wanted = AsideFiles.baseFor(db.fileName, Tag.REPLACED, null, nowMs)
            val aside = DataSetAside.setAsideLocked(app, dir, names, db.fileName, wanted)
            if (aside !is DataSetAside.Outcome.Done) return Outcome.Failed("current library not set aside")
            names = AsideFiles.listing(dir) ?: return Outcome.Failed("folder unlistable")
            if (AsideFiles.live(names, db.fileName).isNotEmpty()) return Outcome.Failed("current library still there")
        }
        AsideFiles.writeJournal(dir, db.fileName, Op.RESTORE, base)
        AsideFiles.removeOwn(AsideFiles.requestFile(dir, db.fileName))
        // A refused rename leaves the journal; the next read finishes it (the live main file is still absent until the last move).
        if (!AsideFiles.move(dir, db.fileName, base, Op.RESTORE)) return Outcome.Failed("rename refused")
        AsideFiles.removeOwn(AsideFiles.journalFile(dir, db.fileName))
        return Outcome.Done
    }

    private fun readable(dir: File, db: SchemaGuard.Db, set: AsideSet): Boolean {
        val version = when (SchemaGuard.readFile(File(dir, set.base), db.expected)) {
            SchemaGuard.Verdict.Ok -> return true
            is SchemaGuard.Verdict.Newer -> return false
            else -> set.nameVersion
        }
        return version == null || version <= db.expected
    }

    /** Runs [block] only while no Room instance of [db] exists in this process, holding the lock its `get()` builds one under. */
    private fun <T> whileClosed(db: SchemaGuard.Db, block: () -> T): T? = when (db) {
        SchemaGuard.Db.RECORDINGS -> RecordingDatabase.whileClosed(block)
        SchemaGuard.Db.TRANSCRIPTS -> TranscriptDatabase.whileClosed(block)
    }

    private fun dismissKey(app: Context, base: String): String = "${versionCode(app)}:$base"

    private fun versionCode(app: Context): Long =
        runCatching { app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode }.getOrDefault(0L)

    private fun prefs(app: Context) = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * r3 (general r2 L7): written to the disk at once off the main thread; on the main thread (the corruption handler can run inside
     * a first open there) queued instead, so no disk write blocks the UI. These keys only decide what the card shows: the damaged
     * library itself is already set aside and its notice posted.
     */
    private fun save(editor: android.content.SharedPreferences.Editor) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) editor.apply() else editor.commit()
    }

    private fun refused(app: Context, db: SchemaGuard.Db, reason: String): Outcome {
        DataSetAside.line(app, SafeLine.of(LibraryLines.SCHEMA_RESTORE_REFUSED, Arg.code(db), DataReasonArg.of(reason)))
        return Outcome.Failed(reason)
    }
}
