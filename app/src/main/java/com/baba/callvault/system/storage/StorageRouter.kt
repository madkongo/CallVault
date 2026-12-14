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
import androidx.documentfile.provider.DocumentFile
import androidx.work.BackoffPolicy
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.system.interop.TranscriptSidecar
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.TimeUnit

/** Routes a finished recording to the configured destination. LOCAL = no-op (already on device).
 *  For DRIVE/BOTH the cadence depends on the sync schedule: IMMEDIATE enqueues a per-recording copy to
 *  the Drive SAF folder (DRIVE also deletes local); DAILY/WEEKLY leave the file on device and rely on the
 *  scheduled [SyncSweepWorker] (ensured via [SyncScheduler.apply]) to batch-copy it later. */
object StorageRouter {
    private const val TAG = "CV:StorageRouter"

    fun route(context: Context, localUri: Uri, displayName: String, mimeType: String) {
        routeCopy(context, localUri, displayName, mimeType, fromCatchUp = false)
    }

    /** [route], saying whether an Immediate copy is queued (or one already is, under its unique name); [fromCatchUp]: G16 §4.4. */
    internal fun routeCopy(context: Context, localUri: Uri, displayName: String, mimeType: String, fromCatchUp: Boolean, bothOnly: Boolean = false): Boolean {
        // An imported file is the user's own audio, not a call we recorded, and under DRIVE the copy
        // is followed by a delete of the local original — so routing one would take their file off
        // the phone. Same gate as the scheduled sweep; see [CloudCopyPolicy.mayGoToCloud].
        if (!CloudCopyPolicy.mayGoToCloud(displayName)) {
            AppLogger.i(TAG, "'$displayName' was imported; leaving it on the device.")
            return false
        }
        val prefs = AppPreferences(context)
        val target = prefs.getStorageTarget()
        if (target == StorageTarget.LOCAL || (bothOnly && target != StorageTarget.BOTH)) return false
        val driveFolder = prefs.getDriveFolderUri()
        if (driveFolder == null) {
            AppLogger.w(TAG, "Storage target is $target but no Drive folder is configured; keeping local copy only.")
            return false
        }
        if (FolderOverlap.overlaps(prefs.getRecordingFolderUri(), driveFolder)) {
            AppLogger.e(TAG, "The Drive folder is the recording folder or overlaps it; keeping '$displayName' on the device.")
            return false
        }

        // DAILY/WEEKLY: don't copy now — ensure the periodic sweep is scheduled and leave the file on device.
        if (prefs.getSyncScheduleMode() != SyncScheduleMode.IMMEDIATE) {
            SyncScheduler.apply(context)
            AppLogger.i(TAG, "Sync schedule is ${prefs.getSyncScheduleMode()}; deferring copy of '$displayName' to the periodic sweep.")
            return false
        }
        val data = Data.Builder()
            .putString(RecordingCopyWorker.KEY_SRC, localUri.toString())
            .putString(RecordingCopyWorker.KEY_DEST_FOLDER, driveFolder.toString())
            .putString(RecordingCopyWorker.KEY_NAME, displayName)
            .putString(RecordingCopyWorker.KEY_MIME, mimeType)
            .putBoolean(RecordingCopyWorker.KEY_DELETE_LOCAL, target == StorageTarget.DRIVE)
            .putBoolean(RecordingCopyWorker.KEY_FROM_CATCH_UP, fromCatchUp)
            .build()
        enqueueCopy(context, displayName, data)
        AppLogger.i(TAG, "Enqueued copy-to-Drive for '$displayName' (target=$target, catch-up=$fromCatchUp)")
        return true
    }

    /** Every copy request's tag (G16 §4.1): the Wi-Fi requeue cancels the ENQUEUED ones by it. */
    const val COPY_TAG = "cv_drive_copy"

    /** The unique work name of [displayName]'s copy (G16 §4.4): one queued copy per name, whoever asks (call end, catch-up). */
    internal fun copyWorkName(displayName: String): String =
        "copy:" + java.security.MessageDigest.getInstance("SHA-1").digest(displayName.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /**
     * Cancels [displayName]'s queued Drive copy when it has NOT started (ENQUEUED or BLOCKED); a running copy is left to finish and
     * is dealt with by its own finish (the upload tombstone). A state that cannot be read cancels nothing. Returns whether it cancelled.
     */
    internal fun cancelCopyIfNotStarted(context: Context, displayName: String): Boolean = runCatching {
        val wm = WorkManager.getInstance(context)
        val states = wm.getWorkInfosForUniqueWork(copyWorkName(displayName)).get(2, TimeUnit.SECONDS).map { it.state }
        val notStarted = states.isNotEmpty() && states.all { it == androidx.work.WorkInfo.State.ENQUEUED || it == androidx.work.WorkInfo.State.BLOCKED }
        if (notStarted) wm.cancelUniqueWork(copyWorkName(displayName))
        notStarted
    }.getOrDefault(false)

    /** A sidecar copy's extra tag: the Wi-Fi requeue leaves these queued (round 2, M1), because the catch-up rebuilds audio only. */
    const val SIDECAR_TAG = "cv_drive_copy_sidecar"

    /**
     * Queues one copy under its unique name, tagged [COPY_TAG], waiting for the network T6 asks (G16 §4.1). Audio uses KEEP (one queued
     * copy per name); a sidecar uses APPEND_OR_REPLACE, so a sidecar rewritten while its copy runs (a re-transcription) is copied again
     * after it instead of being dropped (round 2, L6).
     */
    private fun enqueueCopy(context: Context, displayName: String, data: Data, sidecar: Boolean = false) {
        val builder = OneTimeWorkRequestBuilder<RecordingCopyWorker>()
            .setInputData(data)
            .setConstraints(DriveNetworkRule.copyConstraints(context))
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .addTag(COPY_TAG)
        if (sidecar) builder.addTag(SIDECAR_TAG)
        val policy = if (sidecar) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(context).enqueueUniqueWork(copyWorkName(displayName), policy, builder.build())
    }

    /**
     * How long a copy refused for a merge or un-merge waits before it is queued again (BabApps #582 D4): 5 min, 30 min, 2 h, then 6 h every
     * time after, counted in the request's own data ([RecordingCopyWorker.KEY_BUSY_REQUEUES]), so a parked journal costs a few wakes a day.
     */
    internal val BUSY_REQUEUE_MINUTES = longArrayOf(5L, 30L, 120L, 360L)

    internal fun busyRequeueMinutes(requeues: Int): Long = BUSY_REQUEUE_MINUTES[requeues.coerceIn(0, BUSY_REQUEUE_MINUTES.size - 1)]

    /**
     * Queues [displayName]'s copy afresh after [busyRequeueMinutes] (BabApps #582): it follows the running copy in its unique chain, so
     * it is neither dropped by KEEP while that one runs nor counted against the failure attempts of the one that ended. The release of the
     * run that held the call cancels it and routes afresh (D10).
     */
    internal fun requeueBusyCopy(context: Context, displayName: String, data: Data) {
        val requeues = data.getInt(RecordingCopyWorker.KEY_BUSY_REQUEUES, 0)
        val next = Data.Builder().putAll(data).putInt(RecordingCopyWorker.KEY_BUSY_REQUEUES, requeues + 1).build()
        val request = OneTimeWorkRequestBuilder<RecordingCopyWorker>()
            .setInputData(next)
            .setConstraints(DriveNetworkRule.copyConstraints(context))
            .setInitialDelay(busyRequeueMinutes(requeues), TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .addTag(COPY_TAG)
            .apply { if (data.getBoolean(RecordingCopyWorker.KEY_IS_SIDECAR, false)) addTag(SIDECAR_TAG) }
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(copyWorkName(displayName), ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** Whether the setting that writes [sidecarName] (`.md` transcript or `.json` details) is on. */
    internal fun sidecarMayExist(sidecarName: String, detailsFileOn: Boolean, transcriptSidecarOn: Boolean): Boolean =
        if (TranscriptSidecar.isSidecarName(sidecarName)) transcriptSidecarOn else detailsFileOn

    /**
     * Routes a recording's sidecar (the `.json` details file or the `.md` transcript) to Drive the same
     * way [route] does the audio — but ONLY in [SyncScheduleMode.IMMEDIATE]. DAILY/WEEKLY already copy the
     * whole folder in the scheduled sweep, so the sidecars ride along there; it is only IMMEDIATE that
     * uploads the audio alone and would otherwise leave the sidecars behind (issue #49). Cloud-only
     * deletes the local sidecar after upload, matching the audio, so a DRIVE user is not left with an
     * orphan `.json`/`.md` next to a recording that is gone.
     *
     * [recordingName] is the audio's display name, used only for the import gate (a sidecar name is
     * derived from it); [sidecarName] is the actual file to copy.
     */
    fun routeSidecar(context: Context, recordingName: String, sidecarName: String, mimeType: String) {
        if (!CloudCopyPolicy.mayGoToCloud(recordingName)) return
        val prefs = AppPreferences(context)
        // Both sidecar settings are off by default; looking for a file nobody writes lists the whole folder
        // (about 18 s on 3,000 files), after every call and every transcription (R43).
        if (!sidecarMayExist(sidecarName, prefs.isWriteMetadataFileEnabled(), prefs.isWriteTranscriptSidecarEnabled())) return
        val target = prefs.getStorageTarget()
        if (target == StorageTarget.LOCAL) return
        if (prefs.getSyncScheduleMode() != SyncScheduleMode.IMMEDIATE) return // the sweep handles DAILY/WEEKLY
        val driveFolder = prefs.getDriveFolderUri() ?: return
        val recordingFolder = prefs.getRecordingFolderUri()
        if (FolderOverlap.overlaps(recordingFolder, driveFolder)) return // see route()
        if (recordingFolder == null) {
            AppLogger.w(TAG, "No recording folder; cannot find sidecar '$sidecarName' to copy to Drive.")
            return
        }
        val sidecarUri = runCatching {
            DocumentFile.fromTreeUri(context, recordingFolder)?.findFile(sidecarName)?.uri
        }.getOrNull()
        if (sidecarUri == null) {
            AppLogger.w(TAG, "Sidecar '$sidecarName' not found in the recording folder; nothing to copy.")
            return
        }
        enqueueSidecar(context, sidecarName, sidecarUri, driveFolder, mimeType, target, fromCatchUp = false)
    }

    /**
     * [routeSidecar] with the sidecar's URI already known (the catch-up lists the folder once for all of them, G16 §4.4): the same
     * gates, without a folder search per file.
     */
    fun routeSidecarUri(context: Context, recordingName: String, sidecarName: String, sidecarUri: Uri, mimeType: String, fromCatchUp: Boolean) {
        if (!CloudCopyPolicy.mayGoToCloud(recordingName)) return
        val prefs = AppPreferences(context)
        if (!sidecarMayExist(sidecarName, prefs.isWriteMetadataFileEnabled(), prefs.isWriteTranscriptSidecarEnabled())) return
        val target = prefs.getStorageTarget()
        if (target == StorageTarget.LOCAL || prefs.getSyncScheduleMode() != SyncScheduleMode.IMMEDIATE) return
        val driveFolder = prefs.getDriveFolderUri() ?: return
        if (FolderOverlap.overlaps(prefs.getRecordingFolderUri(), driveFolder)) return
        enqueueSidecar(context, sidecarName, sidecarUri, driveFolder, mimeType, target, fromCatchUp)
    }

    private fun enqueueSidecar(
        context: Context, sidecarName: String, sidecarUri: Uri, driveFolder: Uri, mimeType: String, target: StorageTarget, fromCatchUp: Boolean,
    ) {
        val data = Data.Builder()
            .putString(RecordingCopyWorker.KEY_SRC, sidecarUri.toString())
            .putString(RecordingCopyWorker.KEY_DEST_FOLDER, driveFolder.toString())
            .putString(RecordingCopyWorker.KEY_NAME, sidecarName)
            .putString(RecordingCopyWorker.KEY_MIME, mimeType)
            .putBoolean(RecordingCopyWorker.KEY_DELETE_LOCAL, target == StorageTarget.DRIVE)
            .putBoolean(RecordingCopyWorker.KEY_IS_SIDECAR, true)
            .putBoolean(RecordingCopyWorker.KEY_FROM_CATCH_UP, fromCatchUp)
            .build()
        enqueueCopy(context, sidecarName, data, sidecar = true)
        AppLogger.i(TAG, "Enqueued sidecar copy-to-Drive for '$sidecarName' (target=$target)")
    }
}
