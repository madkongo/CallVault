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

/**
 * The open-time backstop of [SchemaGuard] (G17-C, design review r2 M5-1): the framework helper Room uses anyway, with ONE change.
 * When SQLite reports `onDowngrade(old, new)` (the file's `user_version` is above this build's), the verdict becomes NEWER and a
 * [DataFromNewerAppException] is thrown before Room's own handling runs. The helper opens the file inside a transaction for the
 * version step, so the throw rolls it back and nothing in the file changes. Every other callback goes to Room unchanged.
 *
 * This covers the narrow case the read-only pre-read could not judge (UNKNOWN, for example an unreadable -shm on a newer file):
 * SQLite's own comparison is exact, so nothing is guessed. (androidx.sqlite retries a failed open once after 500 ms and then
 * rethrows a callback's own exception; it deletes a file only for an SQLiteException with allowDataLossOnRecovery, which Room
 * leaves off.)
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
                configuration.allowDataLossOnRecovery,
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
    override fun onCorruption(db: SupportSQLiteDatabase) = room.onCorruption(db)

    override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
        SchemaGuard.markNewer(context, this.db, oldVersion, newVersion)
        throw DataFromNewerAppException(this.db, oldVersion, newVersion)
    }
}
