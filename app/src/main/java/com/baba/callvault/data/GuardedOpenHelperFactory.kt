/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.baba.callvault.system.NewerDataNotice
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.io.File

/**
 * The open-time backstop of [SchemaGuard] (G17-C, design review r2 M5-1): the framework helper Room uses anyway, with ONE change.
 * When SQLite reports `onDowngrade(old, new)` (the file's `user_version` is above this build's), the verdict becomes NEWER and a
 * [DataFromNewerAppException] is thrown before Room's own handling runs. The helper opens the file inside a transaction for the
 * version step, so the throw rolls it back and nothing in the file changes.
 *
 * And ONE more (r2 M1): when SQLite reports the file damaged, it is RENAMED aside ([DataSetAside.setAsideCorrupt]) instead of
 * deleted (androidx's default `onCorruption` deletes the file, -wal, -shm and -journal). The framework then creates a new database,
 * and the user is told: the notice now, and the start-screen card that offers to bring the old one back. When the rename cannot be
 * done, nothing is deleted: the database is HELD and the open fails. Every other callback goes to Room unchanged.
 *
 * This covers the narrow case the read-only pre-read could not judge (UNKNOWN, for example an unreadable -shm on a newer file):
 * SQLite's own comparison is exact, so nothing is guessed. (androidx.sqlite retries a failed open once after 500 ms and then
 * rethrows a callback's own exception; it deletes a file only for an SQLiteException with allowDataLossOnRecovery, which this
 * factory always turns off.)
 */
internal class GuardedOpenHelperFactory(
    private val context: Context,
    private val db: SchemaGuard.Db,
    private val delegate: SupportSQLiteOpenHelper.Factory = FrameworkSQLiteOpenHelperFactory(),
) : SupportSQLiteOpenHelper.Factory {

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        delegate.create(
            SupportSQLiteOpenHelper.Configuration(
                configuration.context,
                configuration.name,
                DowngradeRefusingCallback(context.applicationContext, db, configuration.callback),
                configuration.useNoBackupDirectory,
                // r3 (Kotlin r2 LOW): never on, whatever the configuration asks. With it on, androidx.sqlite DELETES the file when an
                // open fails with an SQLiteException; off, it rethrows and the file is kept (NoDatabaseDeleteTest bans the other forms).
                false,
            )
        )
}

/** Room's callback, except that a downgrade is refused (see [GuardedOpenHelperFactory]). */
internal class DowngradeRefusingCallback(
    private val context: Context,
    private val db: SchemaGuard.Db,
    private val room: SupportSQLiteOpenHelper.Callback,
) : SupportSQLiteOpenHelper.Callback(room.version) {
    override fun onConfigure(db: SupportSQLiteDatabase) = room.onConfigure(db)
    override fun onCreate(db: SupportSQLiteDatabase) = room.onCreate(db)
    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = room.onUpgrade(db, oldVersion, newVersion)
    override fun onOpen(db: SupportSQLiteDatabase) = room.onOpen(db)
    override fun onCorruption(db: SupportSQLiteDatabase) = CorruptionSetAside.handle(context, this.db, db)

    override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
        SchemaGuard.markNewer(context, this.db, oldVersion, newVersion)
        throw DataFromNewerAppException(this.db, oldVersion, newVersion)
    }
}

/** What a damaged database becomes (r2 M1): a set-aside, never a delete. */
internal object CorruptionSetAside {

    fun handle(context: Context, which: SchemaGuard.Db, db: SupportSQLiteDatabase) {
        val app = context.applicationContext
        // An in-memory database has no file, so there is nothing to keep (or to delete).
        val path = runCatching { db.path }.getOrNull()?.takeIf { it.isNotEmpty() && it != ":memory:" } ?: return
        // Closed first, exactly as androidx does before its delete, so no connection writes to a file that moved.
        runCatching { if (db.isOpen) db.close() }
        if (!setAsideFile(app, which, File(path))) {
            SchemaGuard.markHeld(app, which, "damaged, not set aside")
            // Never a new, empty library beside the kept files: the open fails instead.
            throw DataHeldException(which, "damaged, not set aside")
        }
    }

    /**
     * Renames [file]'s set to `<name>.corrupt-<time>` and tells the user (the card's flag, the notice). True when done. Never
     * throws and never takes the guard's lock, so [SchemaGuard] calls it from its own read.
     */
    fun setAsideFile(context: Context, which: SchemaGuard.Db, file: File): Boolean {
        val app = context.applicationContext
        return when (val outcome = DataSetAside.setAsideCorrupt(app, file)) {
            is DataSetAside.Outcome.Done -> {
                DataSetAside.line(app, SafeLine.of(LibraryLines.SCHEMA_CORRUPT_SET_ASIDE, Arg.code(which)))
                if (outcome.asideBase.isNotEmpty()) runCatching { DataRestore.markCorruptUntold(app, outcome.asideBase) }
                runCatching { NewerDataNotice.postCorrupt(app) }
                true
            }
            is DataSetAside.Outcome.Failed -> {
                DataSetAside.line(app, SafeLine.of(LibraryLines.SCHEMA_CORRUPT_REFUSED, Arg.code(which), DataReasonArg.of(outcome.reason)))
                false
            }
        }
    }
}
