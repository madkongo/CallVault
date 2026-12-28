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
import com.baba.callvault.ProcessScope
import com.baba.callvault.data.merge.MergeService
import com.baba.callvault.ui.common.UnMergeUnseen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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

/**
 * Runs an un-merge on the PROCESS scope, not the screen's (BabApps #582): leaving the screen, or the ViewModel being cleared, never stops it
 * and never loses its result. The outcome goes to the screen when [screen] is still alive when the run ends; otherwise the person is told
 * with [UnMergeUnseen] (a toast and an always-on line). The delivery step starts atomically, so it runs even on a scope that was just
 * cancelled and the two answers can never both happen or both be skipped.
 */
internal fun launchUnMerge(
    appContext: Context,
    mergedName: String,
    selection: List<com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem>,
    screen: CoroutineScope,
    refresh: () -> Unit,
    onPartProgress: (Int, Boolean) -> Unit,
    onDone: (MergeFailure?) -> Unit,
) {
    ProcessScope.scope.launch {
        val outcome = MergeService.unMerge(appContext, mergedName, onPartProgress = { index, finished ->
            // Back to the main thread: this drives a list the user is watching, if it is still there.
            screen.launch { onPartProgress(index, finished) }
        })
        com.baba.callvault.data.merge.MergeOffers.deliver(outcome, selection)
        val failure = outcome.failureOrNull()
        screen.launch(start = CoroutineStart.ATOMIC) {
            if (isActive) {
                refresh()
                onDone(failure)
            } else if (failure != null) {
                UnMergeUnseen.tell(appContext, failure, (outcome as? MergeService.Outcome.UnMerged)?.restored ?: 0)
            }
        }
    }
}

internal fun com.baba.callvault.data.merge.MergeIssue.messageId(): Int = when (this) {
    com.baba.callvault.data.merge.MergeIssue.OUTPUT -> com.baba.callvault.R.string.merge_check_outputs
    com.baba.callvault.data.merge.MergeIssue.SELECTION -> com.baba.callvault.R.string.merge_check_selection
    com.baba.callvault.data.merge.MergeIssue.CALL_ACTIVE -> com.baba.callvault.R.string.merge_failed_call_active
    com.baba.callvault.data.merge.MergeIssue.BUSY -> com.baba.callvault.R.string.merge_failed_busy
}
