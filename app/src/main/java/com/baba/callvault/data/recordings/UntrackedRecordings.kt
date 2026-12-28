/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.system.storage.RetentionPolicy
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Recordings sitting in the storage folders that the catalog has no entry for.
 *
 * **Why they exist, and why retention has to see them.** The catalog is the app's whole view of the
 * world — the Home list reads it and [com.baba.callvault.system.storage.RetentionSweepWorker] used to
 * walk nothing else. A file the catalog has forgotten was therefore invisible AND immortal: no period
 * applied to it however old it got. Measured on the maintainer's device on 2026-08-04 with retention set
 * to 7 days, the app showed a correct-looking 64 recordings going back exactly 7 days while 8 files on
 * the device and 123 on Drive had outlived the window, the oldest by 48 days.
 *
 * A delete that forgot the entry even when the file survived put them there (fixed in
 * [RecordingsRepository.deleteFile]), but that is only the cause we happened to find. A storage folder is
 * shared with the user and the OS; a catalog can fall behind reality for reasons the app will never
 * author. Retention is a promise about the folder, not about our bookkeeping, so the sweep reads both.
 */
object UntrackedRecordings {

    private const val TAG = "CV:Untracked"

    /** Untracked copies, split by the folder they were found in — each has its own retention period. */
    data class Found(
        val device: List<RecordingItem>,
        val drive: List<RecordingItem>,
        /** False when the folders could not be read, so the lists are not the whole truth. */
        val complete: Boolean = true,
        /** Files in the folders with no catalogue row (the device folder's, then Drive's), left alone because nothing proves CallVault wrote them (BabApps #157). */
        val leftAlone: List<RecordingItem> = emptyList(),
    ) {
        val total: Int get() = device.size + drive.size
    }

    /**
     * Enumerates the configured folders and returns every copy the catalog is missing. Read-only;
     * deletes nothing. Call OFF the main thread; never throws.
     */
    suspend fun find(context: Context): Found = withContext(Dispatchers.IO) {
        runCatching {
            val prefs = AppPreferences(context)
            val catalogued = RecordingCatalog.allOrNull(context) ?: run {
                AppLogger.w(TAG, "Catalog unreadable; no untracked file can be told apart this run")
                return@withContext Found(emptyList(), emptyList(), complete = false)
            }
            val knownDevice = catalogued.mapNotNull { row -> row.displayName.takeIf { row.localUri != null } }.toSet()
            val knownDrive = catalogued.mapNotNull { row -> row.displayName.takeIf { row.driveUri != null } }.toSet()

            val deviceOrNull = untrackedIn(context, prefs.getRecordingFolderUri(), knownDevice)
            val driveOrNull = untrackedIn(context, prefs.getDriveFolderUri(), knownDrive)
            val complete = deviceOrNull != null && driveOrNull != null
            val device = deviceOrNull?.deletable.orEmpty()
            val drive = driveOrNull?.deletable.orEmpty()
            if (!complete) AppLogger.w(TAG, "A storage folder could not be listed; the untracked count is partial")
            Found(device = device, drive = drive, complete = complete, leftAlone = deviceOrNull?.leftAlone.orEmpty() + driveOrNull?.leftAlone.orEmpty())
        }.getOrElse {
            AppLogger.w(TAG, "Could not enumerate untracked recordings: ${it.message}")
            Found(emptyList(), emptyList(), complete = false)
        }
    }

    /**
     * What one folder holds that the catalog has no entry for: [Split.deletable] is always empty (see [splitByProof]) and
     * [Split.leftAlone] is what was seen. Null when the folder could not be listed.
     */
    private fun untrackedIn(context: Context, folder: android.net.Uri?, known: Set<String>): Split? {
        if (folder == null) return Split(emptyList(), emptyList())
        val listed = RecordingsRepository.enumerateFolderOrNull(context, folder) ?: return null
        return splitByProof(listed, known)
    }

    /** The untracked files of a listing: what may be deleted, and how many were left alone. */
    internal data class Split(val deletable: List<RecordingItem>, val leftAlone: List<RecordingItem>)

    /**
     * A file with no catalogue row has no origin, so nothing proves CallVault wrote it (BabApps #157): none is deletable, whatever its
     * name or template. They are counted and logged; a pull-to-refresh catalogues them (as found, still kept).
     */
    internal fun splitByProof(listed: List<RecordingItem>, known: Set<String>): Split {
        val untracked = listed.filter { it.displayName !in known }
        return Split(emptyList(), untracked)
    }
}
