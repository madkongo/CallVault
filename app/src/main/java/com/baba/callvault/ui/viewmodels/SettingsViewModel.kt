/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.AndroidViewModel
import com.baba.callvault.BuildConfig
import com.baba.callvault.services.debug.DebugNotificationHelper
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.ui.navigation.HomeSection
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.transcription.TranscriptionScheduler
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.summary.SummaryModel
import com.baba.callvault.transcription.model.DownloadNetwork
import com.baba.callvault.transcription.model.DownloadableModel
import com.baba.callvault.transcription.model.ModelDownloadWorker
import com.baba.callvault.transcription.model.ModelTransferWorker
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.system.interop.TranscriptSidecarBackfillWorker
import com.baba.callvault.system.storage.RetentionScheduler
import com.baba.callvault.system.storage.SyncScheduler
import com.baba.callvault.system.storage.UnprovenCount
import com.baba.callvault.system.updates.UpdateScheduler
import com.baba.callvault.data.settings.SettingsImportPlan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.update
import com.baba.callvault.system.diagnostics.SystemLogCollector
import com.baba.callvault.utils.AppLogger

// -------- Screen state & action types owned by this ViewModel

/**
 * Interface defining all user actions that can be triggered from the Settings screen.
 * This abstraction allows Compose overloads without concrete ViewModels, allowing Previews of the Stateless UI.
 */
interface SettingsActions {
    /** Re-reads settings-derived state (e.g. the debug log's size after it is cleared). */
    fun refreshSettings()

    /** Master switch for carrier calls; off is the "app calls only" mode. */
    fun setCarrierRecording(enabled: Boolean)
    fun setAutoRecordIncoming(enabled: Boolean)
    fun setAutoRecordOutgoing(enabled: Boolean)
    /** Outgoing phone calls are recorded from the answer rather than from the dial. */
    fun setRecordFromAnswer(enabled: Boolean)
    fun setVibrationEnabled(enabled: Boolean)
    fun setIgnoreAnonymousIncoming(enabled: Boolean)
    fun setIgnoreCrossCountryIncoming(enabled: Boolean)
    fun setIgnoreCrossCountryOutgoing(enabled: Boolean)
    fun setIgnoreContactsModeIncoming(modeEnum: AppPreferences.IgnoreContactsMode)
    fun setIgnoreContactsModeOutgoing(modeEnum: AppPreferences.IgnoreContactsMode)
    fun setAudioSource(source: String)
    fun setAudioCodec(codec: String)
    fun setAudioBitRate(bitRate: Int)
    fun setThemeMode(mode: AppPreferences.ThemeMode)
    fun setDynamicColorEnabled(enabled: Boolean)
    fun setStartPage(section: HomeSection)
    fun setShowToastsEnabled(enabled: Boolean)
    fun setAppLanguage(languageCode: String)
    fun setLoggingEnabled(enabled: Boolean)
    fun getAppVersion(): String
    fun setFileNameTemplate(template: String)
    fun setStorageTarget(target: StorageTarget)
    fun setDriveFolderUri(uri: android.net.Uri?)
    fun setRetentionLinked(linked: Boolean)
    fun setMinDurationSeconds(seconds: Int)

    fun setWriteMetadataFileEnabled(enabled: Boolean)

    /** "Also back up other audio" (G16 §4.2); [confirmDrive]: the user accepted upload-and-remove for this Drive-only setup. */
    fun setBackupOtherAudio(enabled: Boolean, confirmDrive: Boolean)

    /** "Back up to Drive only on unmetered Wi-Fi" (G16 §4.1); the queued copies are rebuilt under the new rule, off the main thread. */
    fun setDriveWifiOnly(enabled: Boolean)

    /** "Upload again" (G16 §4.4), for exactly the rows the row's [snapshot] counted. */
    fun uploadAgain(snapshot: com.baba.callvault.system.storage.DriveUploadAgain.Snapshot)
    fun setShowSimLabelEnabled(enabled: Boolean)
    fun setRecordStereoEnabled(enabled: Boolean)
    fun setHideRecordingsEnabled(enabled: Boolean)
    fun setWriteTranscriptSidecarEnabled(enabled: Boolean)
    fun exportSettingsJson(): String
    fun importSettings(json: String): Int

    /** What the settings file [json] would do, worked out off the main thread. Nothing is written (G09-A). */
    suspend fun buildImportPlan(json: String): SettingsImportPlan

    /** Applies [plan] without [skipKeys]. Call it on `Dispatchers.Main.immediate`, the thread the rows write on. */
    fun applyImportPlan(plan: SettingsImportPlan, skipKeys: Set<String>): SettingsImportPlan.Outcome

    fun setStorageCapBytes(bytes: Long)

    fun setRetentionLocalDays(days: Int)
    fun setRetentionDriveDays(days: Int)
    fun setRetentionTimeHour(hour: Int)
    fun setRetentionTimeMinute(minute: Int)
    fun setSyncScheduleMode(mode: SyncScheduleMode)
    fun setSyncTimeHour(hour: Int)
    fun setSyncTimeMinute(minute: Int)

    fun setTranscriptionMode(mode: TranscriptionMode)
    fun setTranscriptionHour(hour: Int)
    fun setTranscriptionMinute(minute: Int)
    fun setTranscriptionRequiresCharging(required: Boolean)

    /** Whether tapping Transcribe asks first, with an estimate. */
    fun setTranscriptionConfirmBeforeRun(confirm: Boolean)
    fun setTranscriptionBatchLimit(limit: Int)
    fun setTranscriptionModelId(id: String)
    fun setTranscriptionLanguage(language: String?)

    /** Whether tapping Transcribe asks which language, for phones that take calls in several. */
    fun setTranscriptionAskLanguage(ask: Boolean)

    /** On this phone or a cloud service (#48). The consent dialog has already been answered. */
    fun setTranscriptionService(service: TranscriptionService)

    /** Whether cloud transcription may upload over mobile data. */
    fun setTranscriptionCloudMobileData(allowed: Boolean)
    fun downloadTranscriptionModel(model: TranscriptionModel, network: DownloadNetwork)

    /** Stops a download in progress. The partial file is kept, so resuming does not re-fetch it. */
    fun cancelTranscriptionModelDownload(model: TranscriptionModel)
    fun deleteTranscriptionModel(model: TranscriptionModel)

    /** The summarisation model, which uses the same download machinery at six times the size. */
    fun downloadSummaryModel(model: SummaryModel, network: DownloadNetwork)

    /** Stops a download in progress. The partial file is kept, so resuming does not re-fetch it. */
    fun cancelSummaryModelDownload(model: SummaryModel)
    fun deleteSummaryModel(model: SummaryModel)

    /** Imports either model from a file the user picked (GitHub #58). */
    fun importModel(model: DownloadableModel, source: Uri)

    /** Stops an import; the worker releases the file's grant once the job has let go of it. */
    fun cancelModelImport(model: DownloadableModel)

    /** Saves an installed model to a file the user created, to import after a reinstall. */
    fun backUpModel(model: DownloadableModel, target: Uri)

    /** Stops a backup; the worker deletes the partial file and releases the grant. */
    fun cancelModelBackup(model: DownloadableModel)
    fun setSyncDayOfWeek(day: Int)
    fun setUpdateCheckEnabled(enabled: Boolean)
}

/**
 * The "Brain" of the Settings screen.
 *
 * Navigation and onboarding routing are handled by [AppNavigationViewModel].
 */
class SettingsViewModel(application: Application) : AndroidViewModel(application), SettingsActions {

    /**
     * Application context — safe to store in a ViewModel because it lives as long as the app
     * process, unlike an Activity context which is destroyed and recreated on every rotation.
     */
    private val appContext = application.applicationContext

    /**
     * Read and Manager AppPreference settings
     */
    val preferences = AppPreferences(appContext)

    // -------- Internal mutable state
    // Private so only this ViewModel can mutate it.

    /**
     * Backing store for [updateTrigger].
     */
    private val _updateTrigger = MutableStateFlow(0)

    // -------- Public state

    /**
     * A trigger flow for recomposition.
     */
    val updateTrigger: StateFlow<Int> = _updateTrigger.asStateFlow()

    // -------- Refresh

    /**
     * Retrieves the formatted application version string, including CI run numbers.
     *
     * @return Formatted string like "Version 1.0 (1) - CI Run #1234" or "Version 1.0 (1)"
     */
    override fun getAppVersion(): String {
        return try {
            val packageInfo = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            val base = "Version ${packageInfo.versionName} (${packageInfo.longVersionCode})"
            val ciBuild = BuildConfig.CI_BUILD_NUMBER
            if (ciBuild.lowercase() == "local") {
                "$base - Local Build"
            } else {
                "$base - CI Run #$ciBuild"
            }
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            "Unknown Version"
        }
    }

    /**
     * Triggers a recompose across the settings screen.
     * 
     * **Important:** Jetpack Compose compiler is aggressive when optimizing and will skip
     * recomposition of components if it thinks inputs haven't changed (Dead Parameter Elimination).
     * Since [preferences] reads are not backed by Compose `State`, you must wrap your reads in 
     * `remember(updateTrigger)` in your composables so the compiler knows they must be re-evaluated.
     * 
     * Example:
     * ```kotlin
     * val updateTrigger by viewModel.updateTrigger.collectAsState()
     * val autoRecord = remember(updateTrigger) { preferences.isAutoRecordIncomingEnabled() }
     * ```
     */
    fun refresh() {
        _updateTrigger.update { it + 1 }
    }

    // -------- Recording settings

    /** Re-reads settings-derived state, e.g. the debug log's size after it has been cleared. */
    override fun refreshSettings() = refresh()

    /** Handle carrier calls at all, or ignore them entirely ("app calls only").
     *
     * @param enabled `false` to ignore phone calls — no recording and no standby prompt.
     */
    override fun setCarrierRecording(enabled: Boolean) {
        preferences.setCarrierRecordingEnabled(enabled)
        // D3-1: carrier recording is one of the two things that make the loopback policy wanted.
        com.baba.callvault.services.recording.VoipToggleEffects.resync(appContext)
        refresh()
    }

    /** Turn automatic recording of incoming calls on or off.
     *
     * @param enabled `true` to record incoming calls automatically.
     */
    override fun setAutoRecordIncoming(enabled: Boolean) {
        preferences.setAutoRecordIncomingEnabled(enabled)
        refresh()
    }

    /** Turn automatic recording of outgoing calls on or off.
     *
     * @param enabled `true` to record outgoing calls automatically.
     */
    override fun setAutoRecordOutgoing(enabled: Boolean) {
        preferences.setAutoRecordOutgoingEnabled(enabled)
        refresh()
    }

    override fun setRecordFromAnswer(enabled: Boolean) {
        preferences.setRecordFromAnswerEnabled(enabled)
        refresh()
    }

    /** Enables or disables vibration feedback.
     *
     * @param enabled `true` to vibrate on start/stop.
     */
    override fun setVibrationEnabled(enabled: Boolean) {
        preferences.setVibrationEnabled(enabled)
        refresh()
    }

    /** When enabled, anonymous calls (no caller ID) are not recorded automatically.
     *
     * @param enabled `true` to skip recording calls with no caller ID.
     */
    override fun setIgnoreAnonymousIncoming(enabled: Boolean) {
        preferences.setIgnoreAnonymousIncomingEnabled(enabled)
        // The international-calls switch is its own switch (#79): the call path reads it alone, so nothing is switched off here.
        refresh()
    }

    /**
     * Sets whether to ignore incoming cross-country calls.
     */
    override fun setIgnoreCrossCountryIncoming(enabled: Boolean) {
        preferences.setIgnoreCrossCountryIncomingEnabled(enabled)
        refresh()
    }

    /**
     * Sets whether to ignore outgoing cross-country calls.
     */
    override fun setIgnoreCrossCountryOutgoing(enabled: Boolean) {
        preferences.setIgnoreCrossCountryOutgoingEnabled(enabled)
        refresh()
    }

    /**
     * Sets which incoming contacts to ignore.
     *
     * @param modeEnum The [AppPreferences.IgnoreContactsMode] enum value to set.
     */
    override fun setIgnoreContactsModeIncoming(modeEnum: AppPreferences.IgnoreContactsMode) {
        preferences.setIgnoreContactsModeIncoming(modeEnum)
        refresh()
    }

    /**
     * Sets which outgoing contacts to ignore.
     *
     * @param modeEnum The [AppPreferences.IgnoreContactsMode] enum value to set.
     */
    override fun setIgnoreContactsModeOutgoing(modeEnum: AppPreferences.IgnoreContactsMode) {
        preferences.setIgnoreContactsModeOutgoing(modeEnum)
        refresh()
    }

    /** Saves the audio source to use for recording (e.g. "mic-voice-communication").
     *
     * @param source The audio source key passed to scrcpy's `audio_source` parameter.
     */
    override fun setAudioSource(source: String) {
        preferences.setAudioSource(source)
        refresh()
    }

    /** Saves the audio codec to use ("opus" or "aac").
     *
     * @param codec The codec key string.
     */
    override fun setAudioCodec(codec: String) {
        // One rule, in AppPreferences, so the wizard cannot disagree with this screen — issue #28c.
        preferences.chooseAudioCodec(codec)
        refresh()
    }

    /** Saves the audio bit rate in bits per second (e.g. 16000 = 16 kbps).
     *
     * @param bitRate The bit rate in bps.
     */
    override fun setAudioBitRate(bitRate: Int) {
        preferences.setAudioBitRate(bitRate)
        refresh()
    }

    // -------- File Naming --------

    /** Saves the file name template.
     *
     * @param template The template string.
     */
    override fun setFileNameTemplate(template: String) {
        preferences.setFileNameTemplate(template)
        refresh()
    }

    // -------- Storage settings

    /** Saves the storage target (local, Drive, or both).
     *
     * @param target The [StorageTarget] enum value.
     */
    override fun setStorageTarget(target: StorageTarget) {
        preferences.setStorageTarget(target)
        // The schedule depends on the target too: Drive with a daily/weekly schedule set no sweep until the next start, the phone left one queued (OP9, 2026-11-03).
        SyncScheduler.apply(appContext)
        refresh()
    }

    /** Saves the Google Drive folder URI chosen via SAF.
     *
     * @param uri The URI returned by the SAF tree picker, or null to clear.
     */
    override fun setDriveFolderUri(uri: android.net.Uri?) {
        preferences.setDriveFolderUri(uri)
        SyncScheduler.apply(appContext)
        refresh()
    }

    // -------- Retention settings

    /** Saves whether device & Drive share one retention period. */
    override fun setRetentionLinked(linked: Boolean) {
        preferences.setRetentionLinked(linked)
        refresh()
    }

    /** Saves whether a BCR-compatible details file is written beside each recording. */
    override fun setHideRecordingsEnabled(enabled: Boolean) {
        preferences.setHideRecordingsEnabled(enabled)
        com.baba.callvault.system.storage.HideRecordings.applyAsync(getApplication())
        refresh()
    }

    override fun setWriteMetadataFileEnabled(enabled: Boolean) {
        preferences.setWriteMetadataFileEnabled(enabled)
        refresh()
    }

    override fun uploadAgain(snapshot: com.baba.callvault.system.storage.DriveUploadAgain.Snapshot) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            com.baba.callvault.system.storage.DriveUploadAgain.run(appContext, snapshot)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { refresh() }
        }
    }

    override fun setDriveWifiOnly(enabled: Boolean) {
        preferences.setDriveWifiOnly(enabled)
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { com.baba.callvault.system.storage.DriveCopyRequeue.applyNetwork(appContext) }
        refresh()
    }

    override fun setBackupOtherAudio(enabled: Boolean, confirmDrive: Boolean) {
        preferences.setBackupOtherAudioEnabled(enabled)
        if (enabled && confirmDrive) preferences.setBackupOtherAudioDriveConfirmed(true)
        refresh()
    }

    /** Saves whether each phone call shows which SIM it used. */
    override fun setShowSimLabelEnabled(enabled: Boolean) {
        preferences.setShowSimLabelEnabled(enabled)
        refresh()
    }

    /** Saves whether calls keep each side on its own channel (#74). Takes effect from the next call. */
    override fun setRecordStereoEnabled(enabled: Boolean) {
        preferences.setRecordStereo(enabled)
        refresh()
    }

    override fun setWriteTranscriptSidecarEnabled(enabled: Boolean) {
        preferences.setWriteTranscriptSidecarEnabled(enabled)
        refresh()
        // Turning it on backs up transcripts/notes that already exist, in the background.
        if (enabled) TranscriptSidecarBackfillWorker.enqueue(getApplication())
    }

    override fun exportSettingsJson(): String = preferences.exportToJson()

    override suspend fun buildImportPlan(json: String): SettingsImportPlan =
        withContext(Dispatchers.IO) { SettingsImportPlan.build(json, preferences.currentSettings()) }

    override fun applyImportPlan(plan: SettingsImportPlan, skipKeys: Set<String>): SettingsImportPlan.Outcome {
        val before = SettingsReconcile.ImportBefore.read(preferences)
        val outcome = SettingsImportPlan.applyPinned(preferences, plan, skipKeys)
        if (outcome is SettingsImportPlan.Outcome.Applied) {
            refresh()
            // Preferences alone change nothing that is already running: replay what each changed toggle does (reviews C96, C19; #243).
            if (outcome.count > 0) SettingsReconcile.afterImport(before, SettingsReconcile.effectsFor(getApplication()))
        }
        return outcome
    }

    /** Imports everything the file holds that this version can read, with no question (the dialog path asks first). */
    override fun importSettings(json: String): Int =
        when (val outcome = applyImportPlan(SettingsImportPlan.build(json, preferences.currentSettings()), emptySet())) {
            is SettingsImportPlan.Outcome.Applied -> outcome.count
            SettingsImportPlan.Outcome.Unreadable -> -1
            else -> 0
        }

    /**
     * Saves the shortest recording worth keeping (seconds; 0 = keep every recording).
     *
     * No scheduler to reconcile: this is applied when a recording finishes, not by the daily sweep,
     * so it takes effect from the very next call with nothing to re-enqueue.
     */
    override fun setMinDurationSeconds(seconds: Int) {
        preferences.setMinDurationSeconds(seconds)
        refresh()
    }

    /**
     * Saves the on-device size cap (bytes; 0 = no cap) and reconciles the periodic sweep.
     *
     * Reconciling is not optional here. The cap is enforced by the same daily job as the age
     * periods, and that job is cancelled when there is nothing to sweep for — so a cap set on a
     * device with no age period would never run at all without this call.
     */
    override fun setStorageCapBytes(bytes: Long) = saveCleanUpSetting { preferences.setStorageCapBytes(bytes) }
    /** Saves the on-device retention (days; 0 = keep forever) and reconciles the periodic sweep. */
    override fun setRetentionLocalDays(days: Int) = saveCleanUpSetting { preferences.setRetentionLocalDays(days) }
    /** Saves the Drive retention (days; 0 = keep forever) and reconciles the periodic sweep. */
    override fun setRetentionDriveDays(days: Int) = saveCleanUpSetting { preferences.setRetentionDriveDays(days) }

    /** The last unproven-count refresh a clean-up setting started (tests join it). */
    @androidx.annotation.VisibleForTesting internal var unprovenRefresh: kotlinx.coroutines.Job? = null

    /** Saves one clean-up setting; one that turns retention and the cap all off or back on refreshes the unproven count, then the line (#599). */
    private fun saveCleanUpSetting(save: () -> Unit) {
        val wasOff = UnprovenCount.cleanUpIsOff(appContext)
        save()
        RetentionScheduler.apply(appContext)
        refresh()
        // refresh() only bumps a StateFlow, so it is safe from IO.
        unprovenRefresh = viewModelScope.launch(Dispatchers.IO) { if (UnprovenCount.refreshIfSwitched(appContext, wasOff)) refresh() }
    }

    /** Saves the retention sweep hour (0-23, local) and re-anchors the periodic sweep. */
    override fun setRetentionTimeHour(hour: Int) {
        preferences.setRetentionTimeHour(hour)
        RetentionScheduler.apply(appContext)
        refresh()
    }

    /**
     * Saves when recordings are uploaded to Drive and reconciles the periodic sweep.
     *
     * [SyncScheduler.apply] must run on every change: it is what registers (or cancels) the periodic
     * work, and `StorageRouter.route` reads the mode on each finished call to decide between copying
     * immediately and leaving the file for that sweep. Persisting the preference without reconciling
     * would leave the two disagreeing — recordings held back for a sweep that was never scheduled.
     */
    override fun setSyncScheduleMode(mode: SyncScheduleMode) {
        preferences.setSyncScheduleMode(mode)
        SyncScheduler.apply(appContext)
        refresh()
    }

    /** Saves the scheduled-upload hour (0-23, local) and re-anchors the periodic sweep. */
    override fun setSyncTimeHour(hour: Int) {
        preferences.setSyncTimeHour(hour)
        SyncScheduler.apply(appContext)
        refresh()
    }

    /** Saves the scheduled-upload minute and re-anchors the periodic sweep. */
    override fun setSyncTimeMinute(minute: Int) {
        preferences.setSyncTimeMinute(minute)
        SyncScheduler.apply(appContext)
        refresh()
    }

    // -------- Transcription --------
    //
    // Every setter re-applies the scheduler for the same reason the sync ones do: saving a preference
    // without reconciling WorkManager leaves the two disagreeing, and the user would be looking at a
    // schedule that nothing is actually running to.

    /** Saves Manual/Automatic and schedules or cancels the periodic run accordingly. */
    override fun setTranscriptionMode(mode: TranscriptionMode) {
        preferences.setTranscriptionMode(mode)
        TranscriptionScheduler.apply(appContext)
        refresh()
    }

    /** Saves the automatic-run hour (0-23, local) and re-anchors the periodic run. */
    override fun setTranscriptionHour(hour: Int) {
        preferences.setTranscriptionHour(hour)
        TranscriptionScheduler.apply(appContext)
        refresh()
    }

    /** Saves the automatic-run minute and re-anchors the periodic run. */
    override fun setTranscriptionMinute(minute: Int) {
        preferences.setTranscriptionMinute(minute)
        TranscriptionScheduler.apply(appContext)
        refresh()
    }

    /** Saves whether the automatic run waits for a charger, and re-applies the constraint. */
    override fun setTranscriptionRequiresCharging(required: Boolean) {
        preferences.setTranscriptionRequiresCharging(required)
        TranscriptionScheduler.apply(appContext)
        refresh()
    }

    /**
     * Saves whether tapping Transcribe asks first.
     *
     * No scheduler work: this only governs a dialog. It lives in Settings so the "don't ask again"
     * checkbox in that dialog can be undone.
     */
    override fun setTranscriptionConfirmBeforeRun(confirm: Boolean) {
        preferences.setTranscriptionConfirmBeforeRun(confirm)
        refresh()
    }

    /** Saves how many recordings one automatic run takes on. */
    override fun setTranscriptionBatchLimit(limit: Int) {
        preferences.setTranscriptionBatchLimit(limit)
        refresh()
    }

    /** Saves the chosen model tier. */
    override fun setTranscriptionModelId(id: String) {
        preferences.setTranscriptionModelId(id)
        refresh()
    }

    /** Saves the language passed to whisper, or null to auto-detect. */
    override fun setTranscriptionLanguage(language: String?) {
        preferences.setTranscriptionLanguage(language)
        refresh()
    }

    /** Saves whether tapping Transcribe asks which language first. */
    override fun setTranscriptionAskLanguage(ask: Boolean) {
        preferences.setTranscriptionAskLanguage(ask)
        refresh()
    }

    /** Saves where calls are transcribed, and re-applies the sweep: a cloud run needs a network. */
    override fun setTranscriptionService(service: TranscriptionService) {
        preferences.setTranscriptionService(service)
        TranscriptionScheduler.apply(appContext)
        refresh()
    }

    /** Saves the mobile-data choice and re-applies the sweep's network constraint. */
    override fun setTranscriptionCloudMobileData(allowed: Boolean) {
        preferences.setTranscriptionCloudMobileData(allowed)
        TranscriptionScheduler.apply(appContext)
        // Cloud runs held back for want of mobile data start now instead of on a back-off up to 5 h long (audit #16).
        viewModelScope.launch { TranscriptionScheduler.releaseParked(appContext) }
        refresh()
    }

    /** Queues a model download over [network]: Wi-Fi only unless the user chose mobile data. */
    override fun downloadTranscriptionModel(model: TranscriptionModel, network: DownloadNetwork) {
        ModelDownloadWorker.enqueue(appContext, model, network)
        refresh()
    }

    /**
     * Stops a speech-model download without discarding it.
     *
     * Kept, exactly as the summariser's is: 574 MB is smaller but a resumed download still starts
     * from the banked offset, and re-fetching it because someone needed the Wi-Fi is pure waste.
     */
    override fun cancelTranscriptionModelDownload(model: TranscriptionModel) {
        ModelDownloadWorker.cancel(appContext, model)
        refresh()
    }

    /** Queues the summariser for download over [network]: Wi-Fi only unless the user chose mobile data. */
    override fun downloadSummaryModel(model: SummaryModel, network: DownloadNetwork) {
        ModelDownloadWorker.enqueue(appContext, model, network)
        refresh()
    }

    /**
     * Stops a download without discarding it.
     *
     * The partial file is deliberately kept: at 3.46 GB, throwing away what has already arrived
     * because someone needed the Wi-Fi for ten minutes would be its own small cruelty.
     */
    override fun cancelSummaryModelDownload(model: SummaryModel) {
        ModelDownloadWorker.cancel(appContext, model)
        refresh()
    }

    /** Removes the summariser and any partial download of it, reclaiming about 3.5 GB. */
    override fun deleteSummaryModel(model: SummaryModel) {
        ModelDownloadWorker.cancel(appContext, model)
        ModelRepository.delete(appContext, model)
        refresh()
    }

    /**
     * Queues the import of [source]. The grant is made persistable first, so a job that WorkManager
     * stops and re-runs later — after the picker's temporary grant has gone — can still read the file.
     * Some providers offer no persistable grant; the job then runs on the temporary one, and reports
     * the file unreadable if that lapses rather than failing here.
     */
    override fun importModel(model: DownloadableModel, source: Uri) {
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(source, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.onFailure { AppLogger.w("CV:Settings", "No persistable read grant for the import of ${model.id}: ${it.javaClass.simpleName}") }
        ModelTransferWorker.enqueueImport(appContext, model, source)
        refresh()
    }

    override fun cancelModelImport(model: DownloadableModel) {
        ModelTransferWorker.cancelImport(appContext, model)
        refresh()
    }

    /** Queues the backup to [target], holding a persistable write grant for the reason [importModel] gives. */
    override fun backUpModel(model: DownloadableModel, target: Uri) {
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(target, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }.onFailure { AppLogger.w("CV:Settings", "No persistable write grant for the backup of ${model.id}: ${it.javaClass.simpleName}") }
        ModelTransferWorker.enqueueBackup(appContext, model, target)
        refresh()
    }

    override fun cancelModelBackup(model: DownloadableModel) {
        ModelTransferWorker.cancelBackup(appContext, model)
        refresh()
    }

    /** Removes a downloaded model and any partial download of it. */
    override fun deleteTranscriptionModel(model: TranscriptionModel) {
        ModelDownloadWorker.cancel(appContext, model)
        ModelRepository.delete(appContext, model)
        refresh()
    }

    /** Saves the weekly upload day (Calendar.SUNDAY=1 .. SATURDAY=7) and re-anchors the periodic sweep. */
    override fun setSyncDayOfWeek(day: Int) {
        preferences.setSyncDayOfWeek(day)
        SyncScheduler.apply(appContext)
        refresh()
    }

    /** Saves the retention sweep minute (0-59) and re-anchors the periodic sweep. */
    override fun setRetentionTimeMinute(minute: Int) {
        preferences.setRetentionTimeMinute(minute)
        RetentionScheduler.apply(appContext)
        refresh()
    }

    // -------- In-app updates

    /** Turn the daily update check on or off (also schedules/cancels the periodic worker). */
    override fun setUpdateCheckEnabled(enabled: Boolean) {
        preferences.setUpdateCheckEnabled(enabled)
        if (!enabled) preferences.clearAvailableUpdate()
        UpdateScheduler.apply(appContext)
        refresh()
    }

    // -------- Visual settings

    /** Saves the page the app opens on (BabApps item 133). */
    override fun setStartPage(section: HomeSection) {
        preferences.setStartPage(section)
        refresh()
    }

    /** Saves the app theme.
     *
     * @param mode The ThemeMode enum value.
     */
    override fun setThemeMode(mode: AppPreferences.ThemeMode) {
        preferences.setThemeMode(mode)
        refresh()
    }

    /** Enables or disables Material You colours extracted from the wallpaper.
     *
     * @param enabled `true` to use wallpaper-derived colours; `false` to use the static palette.
     */
    override fun setDynamicColorEnabled(enabled: Boolean) {
        preferences.setDynamicColorEnabled(enabled)
        refresh()
    }

    /** Enables or disables toast notifications.
     *
     * @param enabled `true` to show toast notifications; `false` to disable them.
     */
    override fun setShowToastsEnabled(enabled: Boolean) {
        preferences.setShowToastsEnabled(enabled)
        refresh()
    }

    /** Saves the app language using AppCompat.
     *
     * @param languageCode The BCP-47 language tag describing the locale, or empty to follow system setting.
     */
    override fun setAppLanguage(languageCode: String) {
        val localeList = if (languageCode.isEmpty()) {
            LocaleListCompat.getEmptyLocaleList()
        } else {
            LocaleListCompat.forLanguageTags(languageCode)
        }
        AppCompatDelegate.setApplicationLocales(localeList)
        // Also kept in our own preferences: below Android 13 AppCompat tells notifications and workers nothing
        // until an activity has loaded it (review C143).
        preferences.setAppLanguageTag(languageCode)
        refresh()
    }

    // -------- Debug settings

    /**
     * Turns diagnostic logging on or off. Neither direction deletes anything: only the Delete button does.
     *
     * Turning it on used to clear the previous capture, silently. A reporter whose phone got slow with
     * logging already on flipped the switch again before exporting and lost the slow period (2026-11-08).
     * A line marks where each new session starts instead, so an older capture is still told apart.
     * Either way the persistent "debug logging is on" reminder is posted/cleared to match.
     *
     * @param enabled `true` to start capturing application logs.
     */
    override fun setLoggingEnabled(enabled: Boolean) {
        preferences.setLoggingEnabled(enabled)
        if (enabled) AppLogger.i("CV:Settings", "=== Debug logging switched on; earlier entries kept ===")
        // The recorder host has no way to see this preference, so it has to be pushed. Without it,
        // turning logging on collects the app's side only and the export stays blind to the process
        // that owns the microphone.
        RecorderBackend.syncDiagnostics(appContext)
        DebugNotificationHelper.sync(appContext)
        refresh()

        // Grow logcat's ring while logging runs, and put it back afterwards. The daemon logs nowhere
        // else, and the default 256 KiB buffer holds about a minute on a busy phone — long enough to
        // lose the evidence between reproducing a bug and reaching this screen to share it.
        //
        // Deliberately after the preference is written and the UI has refreshed: this talks to the
        // shell, and the toggle must never wait on it or fail because of it.
        viewModelScope.launch {
            runCatching {
                if (enabled) SystemLogCollector.onLoggingEnabled(appContext)
                else SystemLogCollector.onLoggingDisabled(appContext)
            }.onFailure { AppLogger.w("CV:Settings", "Logcat ring adjustment failed: ${it.message}") }
        }
    }
}
