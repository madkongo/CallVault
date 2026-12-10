/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.merge.MergeFailure
import com.baba.callvault.data.merge.MergeService
import com.baba.callvault.data.recordings.DeviceFolderRescan
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.system.takePersistableFolderPermission
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The failure a merge or un-merge ended with, or null when it worked (moved out of HomeViewModel, C182). */
internal fun MergeService.Outcome.failureOrNull(): MergeFailure? = when (this) {
    is MergeService.Outcome.Refused -> failure
    is MergeService.Outcome.Failed -> failure
    is MergeService.Outcome.Merged, is MergeService.Outcome.UnMerged -> null
}

/**
 * The work of "Choose folder" in the delete dialog (BabApps #557), off the main thread. The picked folder's access is taken (the
 * recordings folder setting is NOT changed: a re-grant, not a folder switch), then the pending-delete drain and the rescan finish what
 * the user asked for. Returns the kept copies that are still there afterwards, to be tried once more through the normal delete, so the
 * dialog comes back with the truth instead of a silent no-op.
 */
internal suspend fun regrantDeleteFolderWork(appContext: Context, picked: Uri, kept: List<RecordingDeleter.CopyPlace>): List<Uri> =
    withContext(Dispatchers.IO) {
        val granted = runCatchingSuspend { appContext.takePersistableFolderPermission(picked) }
            .onFailure { AppLogger.w("CV:HomeViewModel", "The re-picked folder's access could not be kept: ${it.javaClass.simpleName}") }
            .isSuccess
        if (granted) {
            runCatchingSuspend { com.baba.callvault.data.userdata.FolderHealth.refresh(appContext) }
            RecordingDeleter.drain(appContext)
            DeviceFolderRescan.run(appContext)
        }
        val dao = RecordingDatabase.get(appContext).recordingDao()
        kept.map { it.uri }.filter { u -> runCatchingSuspend { dao.findByUri(u.toString()) }.getOrNull() != null }
    }
