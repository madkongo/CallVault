/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import androidx.room.withTransaction
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines

/**
 * The storage review behind "N files aren't known to CallVault as its own" (BabApps #157): the catalogued files retention leaves alone
 * for want of proof, and the user's explicit "these are mine".
 *
 * A file is never adopted automatically. [confirm] writes CONFIRMED only for the files the user ticked, only while the row is still the
 * same document that was listed, and only while it is still unproven ([com.baba.callvault.data.recordings.db.RecordingDao.confirmMine]).
 * The review list, the storage line's count and the confirmation all use [isReviewable], so they cannot disagree.
 */
object UnprovenReview {
    private const val TAG = "CV:UnprovenReview"

    /** SQLite allows 999 bound variables in one statement; a chunk stays well under it. */
    internal const val CHUNK = 400

    /** The origins that prove nothing about who wrote the file and that the user may confirm. UNKNOWN is the drain's, IMPORTED is the user's own import. */
    private val REVIEWABLE = setOf(RecordingOrigin.FOUND, RecordingOrigin.DRIVE_SEEN, RecordingOrigin.LEGACY)

    /**
     * One listed row. [localUri] and [driveUri] are the documents the user saw: a confirmation applies only while the row still holds the same
     * ones, so a different file that took the same name is never adopted. [localBytes] is the size on this phone (0 for a Drive-only row).
     */
    data class Item(
        val displayName: String, val sizeBytes: Long, val lastModified: Long,
        val localUri: String? = null, val driveUri: String? = null, val localBytes: Long = 0L,
    )

    /** What confirming [ticked] files means: [deletedNow] of them are already older than the retention period and go at the next clean-up. */
    data class Preview(val ticked: Int, val deletedNow: Int)

    /** Whether the review lists [entry]: the sweep leaves it alone for want of proof AND the user can say it is theirs. */
    internal fun isReviewable(entry: RecordingEntry, mergedNames: Set<String>): Boolean =
        entry.origin in REVIEWABLE && RetentionPolicy.agesOut(entry.displayName) && !RetentionPolicy.isOursToSweep(entry, mergedNames)

    /** What the sweep leaves alone among [rows] and the user can confirm, newest first: the same test the count uses. */
    internal fun unprovenOf(rows: List<RecordingEntry>, mergedNames: Set<String>): List<Item> =
        rows.filter { isReviewable(it, mergedNames) }.map {
            Item(it.displayName, it.localSizeBytes ?: it.driveSizeBytes ?: 0L, it.lastModified, it.localUri, it.driveUri, it.localSizeBytes ?: 0L)
        }

    /**
     * How many of [items] the next clean-up deletes: a file is judged by the period of the copy it has (phone period for a phone copy, Drive
     * period for a Drive copy). A file with no date is never expired. Starred files are kept by the sweep, so this may count more than is
     * deleted; the screen says starred files are kept.
     */
    fun previewOf(items: Collection<Item>, localDays: Int, driveDays: Int, now: Long): Preview {
        val localCutoff = RetentionPolicy.cutoffFor(localDays, now)
        val driveCutoff = RetentionPolicy.cutoffFor(driveDays, now)
        val going = items.count {
            (it.localUri != null && RetentionPolicy.isExpired(it.lastModified, localCutoff)) ||
                (it.driveUri != null && RetentionPolicy.isExpired(it.lastModified, driveCutoff))
        }
        return Preview(items.size, going)
    }

    /** The review list; null when the catalogue or the merge records cannot be read (nothing is then offered). */
    suspend fun list(context: Context): List<Item>? = runCatchingSuspend {
        val merged = RecordingCatalog.mergedNamesOrNull(context) ?: return@runCatchingSuspend null
        unprovenOf(RecordingDatabase.get(context).recordingDao().getUnprovenOrigin(), merged)
    }.onFailure { AppLogger.w(TAG, "The review list could not be read: ${it.javaClass.simpleName}") }.getOrNull()

    /**
     * Writes the storage line's count and phone bytes from the catalogue as it is now, the same rows [list] shows. Called by the sweep at the
     * end of its run and by [confirm], so the last one to run always leaves the true number and neither can put an older one back. A read that
     * fails writes nothing: the last count stays.
     */
    suspend fun recordCurrent(context: Context) {
        runCatchingSuspend {
            val merged = RecordingCatalog.mergedNamesOrNull(context) ?: return@runCatchingSuspend
            val rows = unprovenOf(RecordingDatabase.get(context).recordingDao().getUnprovenOrigin(), merged)
            UnprovenKept.record(context, rows.size, rows.sumOf { it.localBytes })
        }.onFailure { AppLogger.w(TAG, "The unproven count could not be refreshed: ${it.javaClass.simpleName}") }
    }

    /**
     * Marks [items] as the user's own; returns how many rows changed, or null when the write failed (nothing is then claimed done). The rows
     * are re-read and written in ONE transaction, so a failure changes none of them, and only rows still holding the listed documents (and
     * still unproven) are written, in chunks under SQLite's variable limit.
     */
    suspend fun confirm(context: Context, items: Collection<Item>): Int? = runCatchingSuspend {
        val db = RecordingDatabase.get(context)
        val dao = db.recordingDao()
        val changed = db.withTransaction {
            val current = dao.getUnprovenOrigin().associateBy { it.displayName }
            val same = items.filter { item -> current[item.displayName]?.let { it.localUri == item.localUri && it.driveUri == item.driveUri } == true }
            same.map { it.displayName }.chunked(CHUNK).sumOf { dao.confirmMine(it) }
        }
        RescueLog.usb(context, SafeLine.of(RescueLines.RETENTION_CONFIRMED_MINE, Arg.count(changed)))
        recordCurrent(context)
        changed
    }.onFailure { AppLogger.w(TAG, "The confirmation could not be written: ${it.javaClass.simpleName}") }.getOrNull()
}
