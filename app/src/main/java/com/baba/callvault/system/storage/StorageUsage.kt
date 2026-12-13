/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.text.format.Formatter
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.CatalogMetaEntry
import com.baba.callvault.data.recordings.db.LocalUsageRow
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines

/**
 * What the library uses on this phone (G16 §5.1, #376, T10). Read on IO when the storage section opens; no cache.
 *
 * - [calls], [knownBytes], [unmeasured]: one aggregate over the catalog's device copies. A size is the one recorded at save time,
 *   hence "about"; a row whose size was never measured is counted in [unmeasured] and makes the line say "at least".
 * - [waitingBytes]: [WaitingRecordings.totalBytes].
 * - [free]: the volume that holds the recording folder, or [Free.Unknown] when it cannot be resolved (never a guess).
 * - [movePending]: DRIVE mode only, the last move-candidate count a sweep wrote (display only, never a proof source); null otherwise.
 * - [unprovenKept]: how many files (and bytes) the last complete sweep left alone because nothing proves CallVault wrote them
 *   (BabApps #157); null when never written, or when retention and the cap are both off. Display only.
 * - [spaceLimitSet]: a space limit is set, so the line may say the unproven files do not count toward it.
 */
data class StorageUsage(
    val calls: Int,
    val knownBytes: Long,
    val unmeasured: Int,
    val waitingBytes: Long,
    val free: Free,
    val movePending: Int?,
    val unprovenKept: UnprovenKept.Counts? = null,
    val spaceLimitSet: Boolean = false,
) {
    sealed interface Free {
        /** The phone's own storage (the app's files, and a folder on the phone's shared storage). */
        data class Phone(val bytes: Long) : Free
        /** Another volume (an SD card or USB drive) that holds the recording folder. */
        data class OtherVolume(val bytes: Long) : Free
        data object Unknown : Free
    }
}

/** The T10 sentences, in order: the usage, the waiting bytes, the move progress, the free space. */
object StorageUsageText {
    fun lines(context: Context, usage: StorageUsage): List<String> {
        val res = LocalizedContext.of(context).resources
        fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
        return buildList {
            // A folder on another volume (an SD card) is not "this phone" (round 2, L5).
            val elsewhere = usage.free is StorageUsage.Free.OtherVolume
            val atLeast = if (elsewhere) R.plurals.g16d_usage_at_least_folder else R.plurals.g16d_usage_at_least
            val about = if (elsewhere) R.plurals.g16d_usage_about_folder else R.plurals.g16d_usage_about
            add(
                if (usage.unmeasured > 0) {
                    res.getQuantityString(atLeast, usage.calls, size(usage.knownBytes), usage.calls, usage.unmeasured)
                } else {
                    res.getQuantityString(about, usage.calls, size(usage.knownBytes), usage.calls)
                },
            )
            if (usage.waitingBytes > 0L) add(res.getString(R.string.g16d_usage_waiting, size(usage.waitingBytes)))
            val move = usage.movePending
            if (move != null && move > 0) add(res.getQuantityString(R.plurals.g16d_usage_move_progress, move, move))
            val unproven = usage.unprovenKept
            if (unproven != null && unproven.files > 0) {
                add(res.getQuantityString(R.plurals.g16d_usage_unproven, unproven.files, unproven.files))
                // Phone bytes only ("X of that is on this phone": some may be on Drive only), and no "0 B": a size line only when something is on this phone.
                if (unproven.bytes > 0L) add(res.getString(R.string.g16d_usage_unproven_size, size(unproven.bytes)))
                if (usage.spaceLimitSet) add(res.getString(R.string.g16d_usage_unproven_limit))
            }
            add(
                when (val free = usage.free) {
                    is StorageUsage.Free.Phone -> res.getString(R.string.g16d_usage_free_phone, size(free.bytes))
                    is StorageUsage.Free.OtherVolume -> res.getString(R.string.g16d_usage_free_folder, size(free.bytes))
                    StorageUsage.Free.Unknown -> res.getString(R.string.g16d_usage_free_unknown)
                },
            )
        }
    }
}

/** Reads [StorageUsage]; null when the catalog cannot be read (the row is then hidden, and the always-on line says why). */
object StorageUsageReader {
    private const val TAG = "CV:StorageUsage"

    suspend fun read(
        context: Context,
        localUsage: suspend () -> LocalUsageRow = { RecordingDatabase.get(context).recordingDao().localUsage() },
        waitingBytes: () -> Long = { WaitingRecordings.totalBytes(context) },
        free: () -> StorageUsage.Free = { RecordingVolume.free(context) },
        movePending: suspend () -> Int? = { MovePending.readForDriveMode(context) },
        unprovenKept: suspend () -> UnprovenKept.Counts? = { UnprovenSwitchRefresh.awaitSwitchRefresh(); UnprovenKept.readIfRetentionOn(context) },
        spaceLimitSet: () -> Boolean = { AppPreferences(context).getStorageCapBytes() > 0L },
        log: (SafeLine) -> Unit = { CallEndLog.record(context, it) },
    ): StorageUsage? {
        val row = runCatchingSuspend { localUsage() }.getOrElse {
            AppLogger.w(TAG, "The catalog could not be read for the usage line: ${it.javaClass.simpleName}")
            log(SafeLine.of(RescueLines.STORAGE_USAGE_UNREADABLE))
            return null
        }
        return StorageUsage(
            calls = row.calls,
            knownBytes = row.knownBytes ?: 0L,
            unmeasured = row.unmeasured ?: 0,
            waitingBytes = waitingBytes(),
            free = runCatching(free).getOrDefault(StorageUsage.Free.Unknown),
            movePending = movePending(),
            unprovenKept = unprovenKept(),
            spaceLimitSet = spaceLimitSet(),
        )
    }
}

/**
 * How many files, and how many bytes, the retention sweep left alone because nothing proves CallVault wrote them (BabApps #157): written
 * by a sweep that looked at everything, read by the usage line so the user is told. Display only: never a proof source. Lives in
 * recordings.db with the rows it counts, so a recreated catalog cannot keep an old count.
 */
object UnprovenKept {
    const val KEY = "retention_unproven_count"
    const val KEY_BYTES = "retention_unproven_bytes"
    private const val TAG = "CV:UnprovenKept"

    data class Counts(val files: Int, val bytes: Long)

    /** Never throws: a failed write only leaves the last count on screen. */
    suspend fun record(context: Context, files: Int, bytes: Long) {
        runCatchingSuspend {
            val dao = RecordingDatabase.get(context).catalogMetaDao()
            val now = System.currentTimeMillis()
            dao.put(CatalogMetaEntry(KEY_BYTES, bytes.toString(), now))
            dao.put(CatalogMetaEntry(KEY, files.toString(), now))
        }.onFailure {
            AppLogger.w(TAG, "The unproven count could not be written: ${it.javaClass.simpleName}")
            runCatchingSuspend { CallEndLog.record(context, SafeLine.of(RescueLines.RETENTION_UNPROVEN_COUNT_NOT_WRITTEN, Arg.failure(it))) }
        }
    }

    /** [read], but null while retention and the size cap are both off: nothing is being kept alone then (BabApps #157). */
    suspend fun readIfRetentionOn(context: Context): Counts? {
        val prefs = AppPreferences(context)
        if (prefs.getRetentionLocalDays() <= 0 && prefs.getRetentionDriveDays() <= 0 && prefs.getStorageCapBytes() <= 0L) return null
        return read(context)
    }

    /**
     * The last count; null when never written or unreadable. An unreadable count is told in the always-on log (once per read, and a read
     * happens only when the storage section opens), so a missing sentence is never silent; a count that was never written is not an error.
     */
    suspend fun read(context: Context): Counts? = runCatchingSuspend {
        val dao = RecordingDatabase.get(context).catalogMetaDao()
        val files = dao.value(KEY)?.toIntOrNull() ?: return@runCatchingSuspend null
        Counts(files, dao.value(KEY_BYTES)?.toLongOrNull() ?: 0L)
    }.onFailure {
        AppLogger.w(TAG, "The unproven count could not be read: ${it.javaClass.simpleName}")
        runCatchingSuspend { CallEndLog.record(context, SafeLine.of(RescueLines.RETENTION_UNPROVEN_COUNT_UNREADABLE)) }
    }.getOrNull()
}

/** The free space of the volume that holds the recording folder (decision: never a guess). */
object RecordingVolume {
    private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"
    private const val PRIMARY = "primary"

    /**
     * No folder (the app's default place) or a folder on the phone's shared storage: the phone's own volume, where staging lives too.
     * A tree on another external-storage volume: that volume, found by its id through [StorageManager]. Any other provider (a cloud
     * folder), an unmounted volume or an unreadable reading: [StorageUsage.Free.Unknown].
     */
    fun free(context: Context): StorageUsage.Free = runCatching {
        val app = context.applicationContext
        val folder = AppPreferences(app).getRecordingFolderUri()
        val id = if (folder == null) PRIMARY else volumeIdOf(folder) ?: return@runCatching StorageUsage.Free.Unknown
        if (id == PRIMARY) return@runCatching phone(app.filesDir.usableSpace)
        val volume = app.getSystemService(StorageManager::class.java)?.storageVolumes?.firstOrNull { it.uuid.equals(id, ignoreCase = true) }
        val dir = volume?.directory ?: return@runCatching StorageUsage.Free.Unknown
        if (!dir.isDirectory) StorageUsage.Free.Unknown else StorageUsage.Free.OtherVolume(dir.usableSpace)
    }.getOrDefault(StorageUsage.Free.Unknown)

    private fun phone(bytes: Long): StorageUsage.Free = if (bytes > 0L) StorageUsage.Free.Phone(bytes) else StorageUsage.Free.Unknown

    /** The volume id of an external-storage tree (`primary`, or an SD card's `XXXX-XXXX`); null for any other provider. */
    fun volumeIdOf(folder: Uri?): String? {
        if (folder == null || folder.authority != EXTERNAL_STORAGE) return null
        val treeId = runCatching { DocumentsContract.getTreeDocumentId(folder) }.getOrNull() ?: return null
        return treeId.substringBefore(':').takeIf { it.isNotBlank() }
    }
}

/**
 * The move-progress count (G16 §5.1, r3 L3): the sweep and the catch-up write their candidate count to `catalog_meta`
 * ([KEY]) on every run; the usage line reads it. Display only: never a candidate or proof source. Lives in recordings.db with the
 * rows it counts, so a recreated catalog cannot keep an old count.
 */
object MovePending {
    const val KEY = "move_pending_count"
    private const val TAG = "CV:MovePending"

    /** Never throws: a failed write only leaves the last count on screen. */
    suspend fun record(context: Context, count: Int) {
        runCatchingSuspend {
            RecordingDatabase.get(context).catalogMetaDao().put(CatalogMetaEntry(KEY, count.toString(), System.currentTimeMillis()))
        }.onFailure { AppLogger.w(TAG, "The move count could not be written: ${it.javaClass.simpleName}") }
    }

    /** The last count, in DRIVE mode only; null in any other mode, when never written, or when it cannot be read. */
    suspend fun readForDriveMode(context: Context): Int? {
        if (AppPreferences(context).getStorageTarget() != StorageTarget.DRIVE) return null
        return runCatchingSuspend { RecordingDatabase.get(context).catalogMetaDao().value(KEY)?.toIntOrNull() }
            .onFailure { AppLogger.w(TAG, "The move count could not be read: ${it.javaClass.simpleName}") }
            .getOrNull()
    }
}
