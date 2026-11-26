/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.userdata.FolderHealth
import com.baba.callvault.data.userdata.PausedFolder
import com.baba.callvault.data.userdata.UserSidecarBackfill
import com.baba.callvault.system.storage.FolderOverlap
import com.baba.callvault.system.storage.FolderProtection
import com.baba.callvault.system.storage.HideRecordings
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.takePersistableFolderPermission
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The red "clean-up is paused" card on Home (BabApps #431 round 4): a configured folder has been unreadable long enough to be
 * persistent, and queued calls are being protected because of it. A view model of its own so the Home view model stays out of it.
 * Both actions are one tap: choose the folder again (a picker), or remove the Drive folder. The DEVICE recordings folder can only be
 * chosen again, never removed. When the folder is reconnected or removed the backfill worker re-checks and the card clears.
 */
class FolderPausedCardViewModel(application: Application) : AndroidViewModel(application) {

    // Starts empty and reads off the main thread: the check touches a database.
    private val _paused = MutableStateFlow<List<PausedFolder>>(emptyList())
    val paused: StateFlow<List<PausedFolder>> = _paused.asStateFlow()

    /** The string to show once after a picked folder was refused (a cloud folder, or one that overlaps the other); null when none. */
    private val _refused = MutableStateFlow<Int?>(null)
    val refused: StateFlow<Int?> = _refused.asStateFlow()

    init { refresh() }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            _paused.value = runCatchingSuspend { FolderHealth.paused(getApplication()) }.getOrDefault(emptyList())
        }
    }

    fun refusalShown() { _refused.value = null }

    /** The user picked a folder for the paused slot ([isDrive] says which). */
    fun reconnect(isDrive: Boolean, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val prefs = AppPreferences(app)
            val refusal = when {
                !isDrive && SafHelper.isCloudFolder(uri) -> R.string.folder_cloud_rejected
                isDrive && FolderOverlap.overlaps(prefs.getRecordingFolderUri(), uri) -> R.string.folder_drive_overlaps_recordings
                !isDrive && FolderOverlap.overlaps(uri, prefs.getDriveFolderUri()) -> R.string.folder_drive_overlaps_recordings
                else -> null
            }
            if (refusal != null) { _refused.value = refusal; return@launch }
            app.takePersistableFolderPermission(uri)
            if (isDrive) prefs.setDriveFolderUri(uri) else {
                prefs.setRecordingFolderUri(uri)
                FolderProtection.onFolderChosen(app)
                prefs.setNomediaCreatedByUs(false)
                HideRecordings.applyAsync(app)
            }
            afterChange()
        }
    }

    fun removeDriveFolder() {
        viewModelScope.launch(Dispatchers.IO) {
            AppPreferences(getApplication()).setDriveFolderUri(null)
            afterChange()
        }
    }

    private suspend fun afterChange() {
        val app = getApplication<Application>()
        com.baba.callvault.system.storage.SyncScheduler.apply(app) // as Settings does after a Drive folder change
        FolderHealth.refresh(app) // drops the old folder's state and withdraws the notice at once
        UserSidecarBackfill.scheduleNow(app) // re-checks the queue now: clean-up resumes on its own
        AppLogger.i("CV:FolderPaused", "A paused folder was reconnected or removed")
        refresh()
    }
}
