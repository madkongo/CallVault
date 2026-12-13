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
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.SupersededOriginals
import com.baba.callvault.data.trash.TrashedKeys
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
        val localUri: String? = null, val driveUri: String? = null, val localSize: Long? = null, val driveSize: Long? = null,
    ) {
        /** Phone bytes only (0 for a Drive-only row). */
        val localBytes: Long get() = localSize ?: 0L
    }

    /** What confirming [ticked] files means: [deletedNow] of them are already older than the retention period and go at the next clean-up. */
    data class Preview(val ticked: Int, val phoneCopiesOnly: Int, val permanent: Int)

    /** Whether the review lists [entry]: the sweep leaves it alone for want of proof AND the user can say it is theirs. */
    internal fun isReviewable(entry: RecordingEntry, mergedNames: Set<String>): Boolean =
        entry.origin in REVIEWABLE && RetentionPolicy.agesOut(entry.displayName) && !RetentionPolicy.isOursToSweep(entry, mergedNames)

    /** What the sweep leaves alone among [rows] and the user can confirm, newest first: the same test the count uses. */
    internal fun unprovenOf(rows: List<RecordingEntry>, mergedNames: Set<String>, excluded: Set<String> = emptySet()): List<Item> =
        rows.filter { it.displayName !in excluded && isReviewable(it, mergedNames) }.map {
            Item(it.displayName, it.localSizeBytes ?: it.driveSizeBytes ?: 0L, it.lastModified, it.localUri, it.driveUri, it.localSizeBytes, it.driveSizeBytes)
        }

    /** What [list], [recordCurrent] and [preview] read: the catalogue as the sweep reads it (no superseded originals), the merge outputs, the trashed names. */
    private class Inputs(val rows: List<RecordingEntry>, val merged: Set<String>, val trashed: Set<String>)

    /** Null when any of them cannot be read: an unreadable input proves nothing, as for the sweep. */
    private suspend fun readInputs(context: Context): Inputs? {
        val merged = RecordingCatalog.mergedNamesOrNull(context) ?: return null
        val rows = RecordingCatalog.allOrNull(context)
            ?.let { SupersededOriginals.withoutOrNull(context, it) { e -> e.displayName } } ?: return null
        val trash = TrashedKeys.snapshotOrNull(context) ?: return null
        return Inputs(rows, merged, trash.names)
    }

    private fun AppPreferences.cleanUpIsOff() = getRetentionLocalDays() <= 0 && getRetentionDriveDays() <= 0 && getStorageCapBytes() <= 0L

    /**
     * What confirming [items] would do at the next clean-up, from the SAME planner the sweep uses ([RetentionPlan]): the plan is run on the
     * catalogue as it is and with the rows the user ticked marked CONFIRMED, and the difference is shown. That includes the older own
     * recordings a size cap then evicts because the marked files' bytes now count. [Preview.phoneCopiesOnly]: phone copies removed while a
     * Drive copy stays; [Preview.permanent]: recordings whose last copy goes. Keep marks, the trash, superseded originals and the Drive-copy
     * rule are inputs of the plan. Null when something the sweep reads cannot be read now: the step then cannot say, and the user cannot confirm.
     */
    suspend fun preview(context: Context, items: Collection<Item>): Preview? = runCatchingSuspend {
        val prefs = AppPreferences(context)
        if (prefs.cleanUpIsOff()) return@runCatchingSuspend Preview(items.size, 0, 0)
        val inputs = readInputs(context) ?: return@runCatchingSuspend null
        val settings = RetentionPlan.Settings(
            prefs.getRetentionLocalDays(), prefs.getRetentionDriveDays(), prefs.getStorageCapBytes(), prefs.getStorageTarget(),
            now = System.currentTimeMillis(), assumeDriveCopyProvable = true,
        )
        val rows = inputs.rows
        val localCutoff = RetentionPolicy.cutoffFor(settings.localDays, settings.now)
        val driveCutoff = RetentionPolicy.cutoffFor(settings.driveDays, settings.now)
        fun base(n: String) = n.substringBeforeLast('.', n)
        val bases = HashSet<String>()
        rows.forEach {
            if (it.localUri != null && (settings.capBytes > 0L || RetentionPolicy.isExpired(it.lastModified, localCutoff))) bases += base(it.displayName)
            if (it.driveUri != null && RetentionPolicy.isExpired(it.lastModified, driveCutoff)) bases += base(it.displayName)
        }
        val keepDevice = DurableKeep.load(context, prefs.getRecordingFolderUri(), readBases = bases)
        val keepDrive = DurableKeep.load(context, prefs.getDriveFolderUri(), readBases = bases)
        val other = settings.target != StorageTarget.LOCAL
        // Both folders vote on every copy, an unreadable folder keeps it: the sweep's own rule (row 27), so an unknown never reads as "goes".
        fun kept(own: DurableKeep?, otherKeep: DurableKeep?, e: RecordingEntry, uri: String?, size: Long?) =
            own == null || own.protectsEntry(context, e, uri, size) || (other && (otherKeep == null || otherKeep.protectsEntry(context, e, uri, size)))
        val keptLocal = rows.filter { kept(keepDevice, keepDrive, it, it.localUri, it.localSizeBytes) }.mapTo(HashSet()) { it.displayName }
        val keptDrive = rows.filter { kept(keepDrive, keepDevice, it, it.driveUri, it.driveSizeBytes) }.mapTo(HashSet()) { it.displayName }
        val facts = RetentionPlan.Facts(rows, inputs.merged, inputs.trashed, keptLocal, keptDrive)
        val current = rows.associateBy { it.displayName }
        val marked = items.filter { current[it.displayName]?.let { row -> sameDocument(row, it) } == true }.mapTo(HashSet()) { it.displayName }
        val before = RetentionPlan.plan(facts, settings)
        val after = RetentionPlan.plan(facts.copy(rows = rows.map { if (it.displayName in marked) it.copy(origin = RecordingOrigin.CONFIRMED) else it }), settings)
        Preview(items.size, (after.phoneCopyOnly - before.phoneCopyOnly).size, (after.lastCopy - before.lastCopy).size)
    }.onFailure { AppLogger.w(TAG, "The preview could not be worked out: ${it.javaClass.simpleName}") }.getOrNull()
        .also { if (it == null) told(context, RescueLines.RETENTION_REVIEW_PREVIEW_UNREADABLE) }

    /** An always-on line that can never fail the caller (a committed write stays committed). */
    private fun told(context: Context, line: RescueLines) {
        runCatching { RescueLog.usb(context, SafeLine.of(line)) }
    }

    /** The row is still the very file the user saw: same documents, sizes and date (a SAF document id is path-based, so a URI alone is not enough). */
    private fun sameDocument(row: RecordingEntry, item: Item): Boolean =
        row.localUri == item.localUri && row.driveUri == item.driveUri && row.localSizeBytes == item.localSize &&
            row.driveSizeBytes == item.driveSize && row.lastModified == item.lastModified

    /** The review list; null when the catalogue, the merge records or the trash cannot be read (nothing is then offered). */
    suspend fun list(context: Context): List<Item>? = runCatchingSuspend {
        val inputs = readInputs(context) ?: return@runCatchingSuspend null
        unprovenOf(inputs.rows, inputs.merged, excluded = inputs.trashed)
    }.onFailure { AppLogger.w(TAG, "The review list could not be read: ${it.javaClass.simpleName}") }.getOrNull()
        .also { if (it == null) told(context, RescueLines.RETENTION_REVIEW_LIST_UNREADABLE) }

    /**
     * Writes the storage line's count and phone bytes from the catalogue as it is now, the same rows [list] shows (zero while retention and the
     * cap are both off, as the sweep writes it). Called by the sweep at the end of its run and by [confirm], so the last one to run always
     * leaves the true number and neither can put an older one back. A read that fails writes nothing: the last count stays.
     */
    suspend fun recordCurrent(context: Context) {
        runCatchingSuspend {
            if (AppPreferences(context).cleanUpIsOff()) return@runCatchingSuspend UnprovenKept.record(context, 0, 0L)
            val inputs = readInputs(context) ?: return@runCatchingSuspend
            val rows = unprovenOf(inputs.rows, inputs.merged, excluded = inputs.trashed)
            UnprovenKept.record(context, rows.size, rows.sumOf { it.localBytes })
        }.onFailure { AppLogger.w(TAG, "The unproven count could not be refreshed: ${it.javaClass.simpleName}") }
    }

    /**
     * Marks [items] as the user's own; returns how many rows changed, or null when the write failed (nothing is then claimed done). The rows
     * are re-read and written in ONE transaction, so a failure changes none of them, and only rows still being the very file listed
     * ([sameDocument]) and still unproven are written, in chunks under SQLite's variable limit. What follows the commit (the log line, the
     * recount) is best effort: it can never turn a committed write into a failure.
     */
    suspend fun confirm(context: Context, items: Collection<Item>): Int? {
        val changed = runCatchingSuspend {
            val db = RecordingDatabase.get(context)
            val dao = db.recordingDao()
            db.withTransaction {
                val current = dao.getUnprovenOrigin().associateBy { it.displayName }
                val same = items.filter { item -> current[item.displayName]?.let { sameDocument(it, item) } == true }
                same.map { it.displayName }.chunked(CHUNK).sumOf { dao.confirmMine(it) }
            }
        }.onFailure { AppLogger.w(TAG, "The confirmation could not be written: ${it.javaClass.simpleName}") }.getOrNull()
            ?: run { told(context, RescueLines.RETENTION_CONFIRM_FAILED); return null }
        runCatchingSuspend { RescueLog.usb(context, SafeLine.of(RescueLines.RETENTION_CONFIRMED_MINE, Arg.count(changed))) }
            .onFailure { AppLogger.w(TAG, "The confirmation could not be logged: ${it.javaClass.simpleName}") }
        recordCurrent(context)
        return changed
    }
}
