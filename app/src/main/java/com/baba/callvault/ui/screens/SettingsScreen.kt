/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.provider.Settings
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import android.widget.Toast
import com.baba.callvault.system.diagnostics.ReportBundle
import java.time.LocalDateTime
import java.io.File
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import com.baba.callvault.R
import com.baba.callvault.data.settings.SettingsImportPlan
import com.baba.callvault.ui.navigation.HomeSection
import com.baba.callvault.system.PersistentFolderPickerContract
import com.baba.callvault.system.diagnostics.SystemLogCollector
import com.baba.callvault.system.shareLogFiles
import com.baba.callvault.transcription.model.DownloadNetwork
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.summary.SummaryModel
import com.baba.callvault.transcription.model.DownloadableModel
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.system.storage.FolderOverlap
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.takePersistableFolderPermission
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baba.callvault.ui.common.ContactSelectionDialog
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.common.DebugReportBuilder
import com.baba.callvault.ui.common.OemGateNotice
import com.baba.callvault.ui.common.CvScaffold
import com.baba.callvault.ui.common.CvSectionHeader
import com.baba.callvault.ui.viewmodels.ContactPickerType
import com.baba.callvault.ui.viewmodels.ContactPickerViewModel
import com.baba.callvault.ui.viewmodels.SettingsActions
import com.baba.callvault.ui.viewmodels.SettingsViewModel
import com.baba.callvault.ui.viewmodels.ContactPickerState
import com.mikepenz.aboutlibraries.ui.compose.m3.LibrariesContainer
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mikepenz.aboutlibraries.ui.compose.android.produceLibraries
import android.net.Uri
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Save
import androidx.compose.ui.platform.LocalResources

/**
 * Stateful wrapper for the Settings screen that connects [SettingsViewModel] to [ScopedSettingsContent].
 *
 * @param viewModel Handles saving whenever the user changes a setting.
 * @param onBack    Called when the user taps the top-bar back affordance; the router maps this to
 *                  [com.baba.callvault.ui.viewmodels.AppNavViewModel.navigateBack].
 * @param modifier  Optional modifier for the root scaffold.
 * @param settingsScope The page Settings was opened from.
 * @param onScopeChange Called when the screen's links move to another page's settings.
 */
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier,
    settingsScope: SettingsScope = SettingsScope.ALL,
    onScopeChange: (SettingsScope) -> Unit = {},
    openGroupRequest: SettingsGroup? = null,
    onOpenGroupHandled: () -> Unit = {},
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()

    // Shown while the debug report is being built. Building it makes several ADB round-trips, and on
    // a phone with a flaky transport that is slow — during which the old code showed NOTHING, so the
    // button read as broken, people tapped again, and leaving the screen cancelled the whole thing
    // (the scope above is the composable's). Field-reported by a tester on 2026-09-03 as "the share
    // debug function doesn't work", reproduced as "works only on the second visit".
    var preparingReport by remember { mutableStateOf(false) }


    /**
     * Builds the app's debug report and, within [DebugReportBuilder.SYSTEM_REPORT_BUDGET_MS], the system report. Shared by Share and
     * Save, so both hand over exactly the same thing. The first file is null only when there is nothing to report; the
     * second when the system half could not be collected in time.
     */
    suspend fun buildReports(): Pair<File?, File?> = DebugReportBuilder.build(context)

    // Save as. The reports live in the app's private cache, where no file manager can see them and `adb pull` cannot
    // reach them on a release build, so Share was the only way out — and a user who will not send logs through email
    // or a messenger could not get them at all (mirror176, #28 and #29). Android's own save dialog lets them pick the
    // folder and the name, and needs no storage permission. Both reports go into the one file it creates.
    val saveReportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null || preparingReport) return@rememberLauncherForActivityResult
        scope.launch {
            preparingReport = true
            try {
                val (report, systemReport) = buildReports()
                if (report == null) {
                    Toast.makeText(context, R.string.settings_bugreport_share_empty, Toast.LENGTH_LONG).show()
                    return@launch
                }
                val saved = withContext(Dispatchers.IO) {
                    runCatching {
                        val bundle = ReportBundle.combine(report.readText(), systemReport?.readText())
                        context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bundle.toByteArray()) } != null
                    }.onFailure { AppLogger.w("CV:Settings", "Saving the report failed: ${it.message}") }
                        .getOrDefault(false)
                }
                Toast.makeText(
                    context,
                    if (saved) R.string.settings_bugreport_saved else R.string.settings_bugreport_save_failed,
                    Toast.LENGTH_LONG,
                ).show()
            } finally {
                preparingReport = false
            }
        }
    }

    // Trigger recomposition when settings change by viewmodel.refresh()
    val updateTrigger by viewModel.updateTrigger.collectAsStateWithLifecycle()

    // ContactPickerViewModel owns the contact-loading logic and dialog state.
    val contactPickerViewModel: ContactPickerViewModel = viewModel()
    val contactPickerState by contactPickerViewModel.contactPickerState.collectAsStateWithLifecycle()

    // Folder picker — PersistentFolderPickerContract keeps access alive after a reboot.
    val folderPickerLauncher = rememberLauncherForActivityResult(PersistentFolderPickerContract()) { uri ->
        if (uri != null) {
            if (SafHelper.isCloudFolder(uri)) {
                // Cloud folders (Google Drive, …) reject "rw" and report length asynchronously, which
                // breaks live capture. Refuse it here; the Drive backup option handles cloud copies.
                Toast.makeText(context, resources.getString(R.string.folder_cloud_rejected), Toast.LENGTH_LONG).show()
            } else if (FolderOverlap.overlaps(uri, viewModel.preferences.getDriveFolderUri())) {
                Toast.makeText(context, resources.getString(R.string.folder_drive_overlaps_recordings), Toast.LENGTH_LONG).show()
            } else {
                context.takePersistableFolderPermission(uri)
                viewModel.preferences.setRecordingFolderUri(uri)
                // Calls kept while the folder was not usable are saved into it (review N5).
                com.baba.callvault.system.storage.FolderProtection.onFolderChosen(context)
                // A new folder starts unhidden; carry the setting over to it.
                viewModel.preferences.setNomediaCreatedByUs(false)
                com.baba.callvault.system.storage.HideRecordings.applyAsync(context)
            }
        }
        viewModel.refresh()
    }

    // Drive folder picker — same contract; persists READ + WRITE access across reboots.
    val driveFolderPickerLauncher = rememberLauncherForActivityResult(PersistentFolderPickerContract()) { uri ->
        if (uri != null && FolderOverlap.overlaps(viewModel.preferences.getRecordingFolderUri(), uri)) {
            // The recording folder (or one inside/around it) as "Drive": Drive-only would delete every
            // recording right after saving it (2.4.9 Xiaomi report). See [FolderOverlap].
            Toast.makeText(context, resources.getString(R.string.folder_drive_overlaps_recordings), Toast.LENGTH_LONG).show()
        } else if (uri != null) {
            context.takePersistableFolderPermission(uri)
            viewModel.setDriveFolderUri(uri)
        }
        viewModel.refresh()
    }

    // Export settings to a JSON file the user names — the system save dialog picks place + name, no
    // permission needed. Only device-independent preferences are written (see AppPreferences.EXPORTABLE_KEYS).
    val exportSettingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri, "wt")
                        ?.use { it.write(viewModel.exportSettingsJson().toByteArray()) } != null
                }.onFailure { AppLogger.w("CV:Settings", "Settings export failed: ${it.message}") }
                    .getOrDefault(false)
            }
            Toast.makeText(
                context,
                if (saved) R.string.settings_export_done else R.string.settings_export_failed,
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    // Import settings: pick a JSON file, read it, work out what it would do, then confirm (G09-A).
    var pendingImport by remember { mutableStateOf<Pair<String, SettingsImportPlan>?>(null) }
    val importSettingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } }
                    .getOrNull()
            }
            val plan = if (text.isNullOrBlank()) null else viewModel.buildImportPlan(text)
            if (text == null || plan == null || plan.parseFailed) {
                Toast.makeText(context, R.string.settings_import_failed, Toast.LENGTH_LONG).show()
            } else {
                pendingImport = text to plan
            }
        }
    }

    // Every greyed-out row reads the mode through this, so a mode switch re-greys the whole screen at once.
    // Read straight from preferences inside each row, the rows kept the old mode's state until Settings
    // was reopened (OP9, 2026-10-19) — leaving offline recording looking available in Shizuku mode.
    val privilegedMode = remember(updateTrigger) { viewModel.preferences.getPrivilegedMode() }

    // Seed each picker with its OWN current folder so it opens there, instead of letting
    // Android's DocumentsUI reopen at the last-browsed location (which, after setting Drive,
    // made re-picking the local folder open at the Drive path).
    val onSelectFolder = { folderPickerLauncher.launch(viewModel.preferences.getRecordingFolderUri()) }
    val onSelectDriveFolder = { driveFolderPickerLauncher.launch(viewModel.preferences.getDriveFolderUri()) }
    val onOpenContactsIncoming = { contactPickerViewModel.openContactPicker(ContactPickerType.INCOMING) }
    val onOpenContactsOutgoing = { contactPickerViewModel.openContactPicker(ContactPickerType.OUTGOING) }
    val onConfirmContacts: (Set<String>) -> Unit = { numbers ->
        contactPickerViewModel.confirmContactPicker(numbers)
        // Refresh the screen so the new contact list information is shown immediately after confirming and closing the dialog.
        viewModel.refresh()
    }
    val onDismissContacts = { contactPickerViewModel.dismissContactPicker() }
    // Build the report off the main thread, then hand it to the system share-sheet. The Share
    // entry point is offered in every state; the null branch is a safety net.
    val onShareLogs: () -> Unit = {
        if (!preparingReport) scope.launch {
            preparingReport = true
            try {
                val (report, systemReport) = buildReports()
                if (report != null) {
                    context.shareLogFiles(listOfNotNull(report, systemReport))
                } else {
                    Toast.makeText(context, R.string.settings_bugreport_share_empty, Toast.LENGTH_LONG).show()
                }
            } finally {
                preparingReport = false
            }
        }
    }
    // The save dialog opens first, named with the date and time; the report is built once a place is chosen.
    val onSaveLogs: () -> Unit = {
        if (!preparingReport) {
            val now = LocalDateTime.now()
            saveReportLauncher.launch(
                ReportBundle.suggestedFileName(now.year, now.monthValue, now.dayOfMonth, now.hour, now.minute)
            )
        }
    }
    val onExportSettings = { exportSettingsLauncher.launch("CallVault-settings-${java.time.LocalDate.now()}.json") }
    val onImportSettings = { importSettingsLauncher.launch(arrayOf("application/json", "text/*")) }

    CompositionLocalProvider(LocalPrivilegedMode provides privilegedMode) {
        ScopedSettingsContent(
            preferences = viewModel.preferences,
            updateTrigger = updateTrigger,
            actions = viewModel,
            contactPickerState = contactPickerState,
            onBack = onBack,
            onSelectFolder = onSelectFolder,
            onSelectDriveFolder = onSelectDriveFolder,
            onOpenContactsIncoming = onOpenContactsIncoming,
            onOpenContactsOutgoing = onOpenContactsOutgoing,
            onConfirmContacts = onConfirmContacts,
            onDismissContacts = onDismissContacts,
            onShareLogs = onShareLogs,
            onSaveLogs = onSaveLogs,
            onExportSettings = onExportSettings,
            onImportSettings = onImportSettings,
            scope = settingsScope,
            onScopeChange = onScopeChange,
            openGroupRequest = openGroupRequest,
            onOpenGroupHandled = onOpenGroupHandled,
            modifier = modifier
        )
    }

    // Modal on purpose: it gives the tap an immediate answer, and it stops a second tap or a walk
    // back to the previous screen from cancelling work that is already under way.
    if (preparingReport) {
        AlertDialog(
            onDismissRequest = { },
            confirmButton = {},
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(16.dp))
                    Text(stringResource(R.string.settings_bugreport_preparing))
                }
            },
        )
    }

    // Confirm before changing the current settings with an imported file. The write runs on Main.immediate, the thread the rows
    // write on, so nothing can land between the check that nothing moved and the write.
    pendingImport?.let { (json, plan) ->
        SettingsImportDialog(
            plan = plan,
            onCancel = { pendingImport = null },
            onImport = { skipKeys ->
                pendingImport = null
                scope.launch(Dispatchers.Main.immediate) {
                    when (val outcome = viewModel.applyImportPlan(plan, skipKeys)) {
                        is SettingsImportPlan.Outcome.Applied -> {
                            val done = resources.getString(R.string.settings_import_done, outcome.count)
                            val skipped = if (plan.skipped.isEmpty()) "" else "\n" + resources.getString(R.string.g09_import_skipped, plan.skipped.size)
                            Toast.makeText(context, done + skipped, Toast.LENGTH_LONG).show()
                        }
                        SettingsImportPlan.Outcome.Changed -> {
                            Toast.makeText(context, R.string.g09_import_changed_meanwhile, Toast.LENGTH_LONG).show()
                            pendingImport = json to viewModel.buildImportPlan(json)
                        }
                        SettingsImportPlan.Outcome.Unreadable ->
                            Toast.makeText(context, R.string.settings_import_failed, Toast.LENGTH_LONG).show()
                        SettingsImportPlan.Outcome.WriteFailed ->
                            Toast.makeText(context, R.string.g09_import_write_failed, Toast.LENGTH_LONG).show()
                    }
                }
            },
        )
    }
}

// ── Settings sections ──────────────────────────────────────────────────────────────────────

/**
 * Safe Compose Preview for Settings.
 */
@Preview(showBackground = true)
@Composable
private fun SettingsScreenPreview() {
    MaterialTheme {
        val mockContext = LocalContext.current
        val dummyPreferences = AppPreferences(mockContext)
        val dummyActions = object : SettingsActions {
            override fun refreshSettings() {}
            override fun setCarrierRecording(enabled: Boolean) {}
            override fun setAutoRecordIncoming(enabled: Boolean) {}
            override fun setAutoRecordOutgoing(enabled: Boolean) {}
            override fun setRecordFromAnswer(enabled: Boolean) {}
            override fun setVibrationEnabled(enabled: Boolean) {}
            override fun setIgnoreAnonymousIncoming(enabled: Boolean) {}
            override fun setIgnoreCrossCountryIncoming(enabled: Boolean) {}
            override fun setIgnoreCrossCountryOutgoing(enabled: Boolean) {}
            override fun setIgnoreContactsModeIncoming(modeEnum: AppPreferences.IgnoreContactsMode) {}
            override fun setIgnoreContactsModeOutgoing(modeEnum: AppPreferences.IgnoreContactsMode) {}
            override fun setAudioSource(source: String) {}
            override fun setAudioCodec(codec: String) {}
            override fun setAudioBitRate(bitRate: Int) {}
            override fun setThemeMode(mode: AppPreferences.ThemeMode) {}
            override fun setDynamicColorEnabled(enabled: Boolean) {}
            override fun setStartPage(section: HomeSection) {}
            override fun setShowToastsEnabled(enabled: Boolean) {}
            override fun setAppLanguage(languageCode: String) {}
            override fun setLoggingEnabled(enabled: Boolean) {}
            override fun getAppVersion(): String = "Version 1.0.0 (Mock)"
            override fun setFileNameTemplate(template: String) {}
            override fun setStorageTarget(target: StorageTarget) {}
            override fun setDriveFolderUri(uri: android.net.Uri?) {}
            override fun setRetentionLinked(linked: Boolean) {}
            override fun setMinDurationSeconds(seconds: Int) {}
            override fun setWriteMetadataFileEnabled(enabled: Boolean) {}
            override fun setBackupOtherAudio(enabled: Boolean, confirmDrive: Boolean) {}
            override fun setDriveWifiOnly(enabled: Boolean) {}
            override fun uploadAgain(snapshot: com.baba.callvault.system.storage.DriveUploadAgain.Snapshot) {}
            override fun setShowSimLabelEnabled(enabled: Boolean) {}
            override fun setRecordStereoEnabled(enabled: Boolean) {}
            override fun setHideRecordingsEnabled(enabled: Boolean) {}
            override fun setWriteTranscriptSidecarEnabled(enabled: Boolean) {}
            override fun exportSettingsJson(): String = "{}"
            override fun importSettings(json: String): Int = 0
            override suspend fun buildImportPlan(json: String) = SettingsImportPlan.EMPTY_FAILED
            override fun applyImportPlan(plan: SettingsImportPlan, skipKeys: Set<String>) = SettingsImportPlan.Outcome.Unreadable
            override fun setStorageCapBytes(bytes: Long) {}
            override fun setRetentionLocalDays(days: Int) {}
            override fun setRetentionDriveDays(days: Int) {}
            override fun setRetentionTimeHour(hour: Int) {}
            override fun setRetentionTimeMinute(minute: Int) {}
            override fun setSyncScheduleMode(mode: SyncScheduleMode) {}
            override fun setTranscriptionMode(mode: TranscriptionMode) {}
            override fun setTranscriptionHour(hour: Int) {}
            override fun setTranscriptionMinute(minute: Int) {}
            override fun setTranscriptionRequiresCharging(required: Boolean) {}
        override fun setTranscriptionConfirmBeforeRun(confirm: Boolean) {}
            override fun setTranscriptionBatchLimit(limit: Int) {}
            override fun setTranscriptionModelId(id: String) {}
            override fun setTranscriptionLanguage(language: String?) {}
            override fun setTranscriptionAskLanguage(ask: Boolean) {}
            override fun setTranscriptionService(service: com.baba.callvault.transcription.cloud.TranscriptionService) {}
            override fun setTranscriptionCloudMobileData(allowed: Boolean) {}
            override fun downloadTranscriptionModel(model: TranscriptionModel, network: DownloadNetwork) {}
            override fun cancelTranscriptionModelDownload(model: TranscriptionModel) {}
            override fun deleteTranscriptionModel(model: TranscriptionModel) {}
            override fun downloadSummaryModel(model: SummaryModel, network: DownloadNetwork) {}
            override fun cancelSummaryModelDownload(model: SummaryModel) {}
            override fun deleteSummaryModel(model: SummaryModel) {}
            override fun importModel(model: DownloadableModel, source: Uri) {}
            override fun cancelModelImport(model: DownloadableModel) {}
            override fun backUpModel(model: DownloadableModel, target: Uri) {}
            override fun cancelModelBackup(model: DownloadableModel) {}
            override fun setSyncTimeHour(hour: Int) {}
            override fun setSyncTimeMinute(minute: Int) {}
            override fun setSyncDayOfWeek(day: Int) {}
            override fun setUpdateCheckEnabled(enabled: Boolean) {}
        }

        ScopedSettingsContent(
            preferences = dummyPreferences,
            updateTrigger = 0,
            actions = dummyActions,
            contactPickerState = null,
            onBack = {},
            onSelectFolder = {},
            onSelectDriveFolder = {},
            onOpenContactsIncoming = {},
            onOpenContactsOutgoing = {},
            onConfirmContacts = {},
            onDismissContacts = {},
            onShareLogs = {},
            onSaveLogs = {},
            onExportSettings = {},
            onImportSettings = {},
            scope = SettingsScope.ALL,
            onScopeChange = {},
        )
    }
}
