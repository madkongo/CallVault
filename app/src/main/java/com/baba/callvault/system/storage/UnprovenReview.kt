/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines

/**
 * The storage review behind "N files aren't known to CallVault as its own" (BabApps #157): the catalogued files retention leaves alone
 * for want of proof, and the user's explicit "these are mine".
 *
 * A file is never adopted automatically. [confirm] writes CONFIRMED only for the names the user ticked, and only on a row that is
 * still unproven when the statement runs ([com.baba.callvault.data.recordings.db.RecordingDao.confirmMine]).
 */
object UnprovenReview {
    private const val TAG = "CV:UnprovenReview"

    /** SQLite allows 999 bound variables in one statement; a chunk stays well under it. */
    internal const val CHUNK = 400

    data class Item(val displayName: String, val sizeBytes: Long, val lastModified: Long)

    /** What the sweep leaves alone among [rows], newest first: the same test the sweep asks, so the list and the count agree. */
    internal fun unprovenOf(rows: List<RecordingEntry>, mergedNames: Set<String>): List<Item> =
        rows.filter { RetentionPolicy.agesOut(it.displayName) && !RetentionPolicy.isOursToSweep(it, mergedNames) }
            .map { Item(it.displayName, it.localSizeBytes ?: it.driveSizeBytes ?: 0L, it.lastModified) }

    /** The review list; null when the catalogue or the merge records cannot be read (nothing is then offered). */
    suspend fun list(context: Context): List<Item>? = runCatchingSuspend {
        val merged = RecordingCatalog.mergedNamesOrNull(context) ?: return@runCatchingSuspend null
        unprovenOf(RecordingDatabase.get(context).recordingDao().getUnprovenOrigin(), merged)
    }.onFailure { AppLogger.w(TAG, "The review list could not be read: ${it.javaClass.simpleName}") }.getOrNull()

    /** Marks [names] as the user's own; returns how many rows changed, or null when a write failed (nothing is then claimed done). */
    suspend fun confirm(context: Context, names: Collection<String>): Int? = runCatchingSuspend {
        val dao = RecordingDatabase.get(context).recordingDao()
        val wanted = names.toHashSet()
        val bytes = dao.getUnprovenOrigin().filter { it.displayName in wanted }.sumOf { it.localSizeBytes ?: it.driveSizeBytes ?: 0L }
        val changed = wanted.chunked(CHUNK).sumOf { dao.confirmMine(it) }
        RescueLog.usb(context, SafeLine.of(RescueLines.RETENTION_CONFIRMED_MINE, Arg.count(changed)))
        // The storage line's count is the last sweep's; take the confirmed files off it now rather than leave it wrong until the next one.
        if (changed > 0) UnprovenKept.read(context)?.let { UnprovenKept.record(context, (it.files - changed).coerceAtLeast(0), (it.bytes - bytes).coerceAtLeast(0L)) }
        changed
    }.onFailure { AppLogger.w(TAG, "The confirmation could not be written: ${it.javaClass.simpleName}") }.getOrNull()
}
