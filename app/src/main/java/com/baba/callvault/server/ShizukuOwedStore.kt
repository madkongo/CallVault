/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context

/**
 * The one fact [ShizukuBackend] keeps across app processes (BabApps #519 item 2): a Shizuku recorder removal is owed. An install over
 * replaces the app process, and a debt held only in memory vanished with it, with no line. Its own tiny preferences file, so
 * `AppPreferences` (at its size cap) is not touched. Never throws: [read] says null when the file cannot be read (the debt is then not restored, which the caller says; the next stop in
 * standalone mode still removes a stray service, which is what the start does anyway), and [save]
 * says whether the write reached the disk so its caller can log a failure.
 */
internal object ShizukuOwedStore {

    private const val FILE = "shizuku_owed_removal"
    private const val KEY = "owed"

    /** What the file says: true or false, or null when it cannot be read (the caller says so; it is never silently "not owed"). */
    fun read(context: Context): Boolean? =
        runCatching { context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY, false) }.getOrNull()

    /** [commit] is for a worker thread (it waits for the disk); the main thread passes false and the write is queued. */
    fun save(context: Context, owed: Boolean, commit: Boolean): Boolean = runCatching {
        val edit = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY, owed)
        if (commit) edit.commit() else { edit.apply(); true }
    }.getOrDefault(false)
}
