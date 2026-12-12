/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Context
import java.io.File

/**
 * Where the debug log lives, and its size cap (G16 §5.2, M7, L4).
 *
 * `noBackupFilesDir`, not `cacheDir`: the call-start `allocateBytes` asks Android to clear cached files across all apps, CallVault
 * included, and the debug log is needed exactly in a storage-full report. The share copy still goes into `cacheDir/logs` (the only
 * folder the FileProvider exposes); that copy is short-lived and may be cleared at no cost.
 *
 * The cap is the line-based one AppLogger always had ([AppLogger] `MAX_LOG_LINES` / `LINES_TO_KEEP`), applied by [trim] to whatever
 * file [location] names, so it holds at the new path too: a file Android no longer clears must still stay bounded.
 */
internal object DebugLogFile {

    const val NAME = "app_debug.log"

    /** The debug log file. */
    fun location(context: Context): File = File(context.applicationContext.noBackupFilesDir, NAME)

    /**
     * The first start after the update: the log an earlier version kept in `cacheDir` is moved to [location], once. Returns true when
     * a file was moved. Never throws; a failure leaves the old file where it was (it is only a debug log).
     */
    fun moveOldOnce(context: Context): Boolean = runCatching {
        val old = File(context.applicationContext.cacheDir, NAME)
        if (!old.isFile) return@runCatching false
        val target = location(context)
        target.parentFile?.mkdirs()
        // Same filesystem (/data/data/<pkg>), so a rename is the normal case. A log beside an existing one is appended, never dropped.
        if (!target.exists() && old.renameTo(target)) return@runCatching true
        old.inputStream().use { input -> java.io.FileOutputStream(target, true).use { input.copyTo(it) } }
        old.delete()
        true
    }.getOrDefault(false)

    /**
     * Keeps the last [keep] lines of [file] and returns how many it now holds (the log's rotation, review of the cap at the new path).
     * A missing file holds none.
     */
    fun trim(file: File, keep: Int): Int {
        if (!file.exists()) return 0
        val kept = file.readLines().takeLast(keep)
        file.writeText(kept.joinToString("\n") + "\n")
        return kept.size
    }
}
