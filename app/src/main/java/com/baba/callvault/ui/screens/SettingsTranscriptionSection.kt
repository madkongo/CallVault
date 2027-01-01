/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.baba.callvault.R
import kotlinx.coroutines.flow.first
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.transcription.TranscriptionQueue
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.transcription.model.TranscriptionModelOffer
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.baba.callvault.transcription.TranscriptionLanguageChoice
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.ui.common.TranscriptionLabels
import com.baba.callvault.ui.common.TranscriptionLanguagePicker
import com.baba.callvault.ui.common.TranscriptionTimeDialog
import com.baba.callvault.ui.common.formatRunTime
import com.baba.callvault.ui.common.M3DropdownField
import com.baba.callvault.ui.common.OptionItem
import com.baba.callvault.ui.viewmodels.SettingsActions
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Translate

/**
 * When transcription runs: the mode, then the run time and batch size (automatic only), then "only while
 * charging" (any automatic mode).
 */
@Composable
internal fun TranscriptionScheduleRows(preferences: AppPreferences, updateTrigger: Int, actions: SettingsActions) {
    val mode = remember(updateTrigger) { preferences.getTranscriptionMode() }
    val hour = remember(updateTrigger) { preferences.getTranscriptionHour() }
    val minute = remember(updateTrigger) { preferences.getTranscriptionMinute() }
    val requiresCharging = remember(updateTrigger) { preferences.getTranscriptionRequiresCharging() }
    val batchLimit = remember(updateTrigger) { preferences.getTranscriptionBatchLimit() }
    var showTimePicker by remember { mutableStateOf(false) }

    TranscriptionModeField(mode = mode, onModeChange = { actions.setTranscriptionMode(it) })

    // Dual-SIM only, and only for "after each call": a one-SIM phone has nothing to choose, and
    // the nightly sweep is not a per-call rule (issue #81). Hidden entirely until both are true.
    if (mode == TranscriptionMode.AFTER_EACH_CALL) {
        TranscriptionSimChoices(preferences, updateTrigger)
    }

    // Only the scheduled sweep has a run time and a backlog size to choose. Per-call has neither:
    // it runs when a call ends, and only ever on that one call.
    if (mode == TranscriptionMode.AUTOMATIC) {
        NavigationRow(
            icon = Icons.Filled.Schedule,
            label = stringResource(R.string.transcription_time_label),
            value = formatRunTime(hour, minute),
            onClick = { showTimePicker = true }
        )

        if (showTimePicker) {
            TranscriptionTimeDialog(
                hour = hour,
                minute = minute,
                onDismiss = { showTimePicker = false },
                onConfirm = { h, m ->
                    actions.setTranscriptionHour(h)
                    actions.setTranscriptionMinute(m)
                    showTimePicker = false
                }
            )
        }

        val batchOptions = TranscriptionLabels.BATCH_LIMIT_OPTIONS.map { limit ->
            OptionItem(
                limit.toString(),
                if (limit == TranscriptionQueue.NO_LIMIT) {
                    stringResource(R.string.transcription_batch_no_limit)
                } else {
                    limit.toString()
                }
            )
        }
        DropdownRow {
            M3DropdownField(
                label = stringResource(R.string.transcription_batch_label),
                selected = batchOptions.find { it.key == batchLimit.toString() } ?: batchOptions.first(),
                options = batchOptions,
                onOptionSelected = { actions.setTranscriptionBatchLimit(it.key.toIntOrNull() ?: 25) }
            )
        }
    }

    // Shown for both automatic modes. It matters most for per-call, where a call can end anywhere:
    // the run then waits for a charger rather than being skipped.
    if (mode != TranscriptionMode.MANUAL) {
        SettingsToggleRow(
            icon = Icons.Filled.BatteryChargingFull,
            label = stringResource(R.string.transcription_charging_title),
            description = stringResource(R.string.transcription_charging_subtitle),
            checked = requiresCharging,
            onCheckedChange = { actions.setTranscriptionRequiresCharging(it) }
        )
    }
}

/** The speech-model dropdown, reading and writing the stored model id. */
@Composable
internal fun TranscriptionModelChoiceRow(preferences: AppPreferences, updateTrigger: Int, actions: SettingsActions) {
    val modelId = remember(updateTrigger) { preferences.getTranscriptionModelId() }
    val language = remember(updateTrigger) { preferences.getTranscriptionLanguage() }
    TranscriptionModelField(
        modelId = modelId,
        offered = rememberOfferedTranscriptionModels(language, modelId),
        onModelChange = { actions.setTranscriptionModelId(it) }
    )
}

/**
 * The one language transcripts and summaries share, and "ask me each time" directly under the language it
 * overrides, because it only makes sense as an answer to "but this call was in another language".
 */
@Composable
internal fun TranscriptionLanguageRows(preferences: AppPreferences, updateTrigger: Int, actions: SettingsActions) {
    val language = remember(updateTrigger) { preferences.getTranscriptionLanguage() }
    val askLanguage = remember(updateTrigger) { preferences.getTranscriptionAskLanguage() }
    // Keyed to the same trigger as the rest, so the list follows a model or service change made on this page
    // (review C159; it used to keep the model it was first drawn with).
    val modelId = remember(updateTrigger) { preferences.getTranscriptionModelId() }
    val isCloud = remember(updateTrigger) { preferences.getTranscriptionService() != TranscriptionService.ON_DEVICE }

    TranscriptionLanguageField(
        language = language,
        modelId = modelId,
        isCloud = isCloud,
        // No longer clears the summary language (BabApps item 135): that is its own setting now, so changing
        // the language to listen for must not undo a fixed summary language the user chose.
        onLanguageChange = { chosen -> actions.setTranscriptionLanguage(chosen) }
    )

    SettingsToggleRow(
        icon = Icons.Filled.Translate,
        label = stringResource(R.string.transcription_ask_language_title),
        description = stringResource(R.string.transcription_ask_language_subtitle),
        checked = askLanguage,
        onCheckedChange = { actions.setTranscriptionAskLanguage(it) }
    )
}

/**
 * Ask before transcribing. Its home is here so the "don't ask again" checkbox in the dialog can be undone
 * — a dialog that can permanently remove itself with no way back would be a trap.
 */
@Composable
internal fun TranscriptionConfirmRow(preferences: AppPreferences, updateTrigger: Int, actions: SettingsActions) {
    val confirmBeforeRun = remember(updateTrigger) { preferences.getTranscriptionConfirmBeforeRun() }
    SettingsToggleRow(
        icon = Icons.Filled.Schedule,
        label = stringResource(R.string.transcription_confirm_title),
        description = stringResource(R.string.transcription_confirm_subtitle),
        checked = confirmBeforeRun,
        onCheckedChange = { actions.setTranscriptionConfirmBeforeRun(it) }
    )
}

/**
 * Download, cancel or delete the chosen speech model. Shared with the wizard, which offers the same
 * download. These rows also replaced a pair that read `installedModels` once per updateTrigger: a download
 * that ran while this section was open showed nothing at all, and only reached "Downloaded and ready" if
 * some unrelated setting happened to bump the trigger.
 */
@Composable
internal fun TranscriptionModelDownloadRows(preferences: AppPreferences, updateTrigger: Int, actions: SettingsActions) {
    val modelId = remember(updateTrigger) { preferences.getTranscriptionModelId() }
    val selectedModel = TranscriptionModel.fromId(modelId) ?: TranscriptionModel.DEFAULT
    val language = remember(updateTrigger) { preferences.getTranscriptionLanguage() }
    TinyAsrLanguagesOr(selectedModel, language, updateTrigger) { shownModel -> TranscriptionModelRows(
        model = shownModel,
        updateTrigger = updateTrigger,
        onDownload = { model, network -> actions.downloadTranscriptionModel(model, network) },
        onCancel = { actions.cancelTranscriptionModelDownload(it) },
        onDelete = { actions.deleteTranscriptionModel(it) },
        onImport = { model, uri -> actions.importModel(model, uri) },
        onCancelImport = { actions.cancelModelImport(it) },
        onBackup = { model, uri -> actions.backUpModel(model, uri) },
        onCancelBackup = { actions.cancelModelBackup(it) }
    ) }
}

/** The paragraph saying what the chosen mode means in practice. */
@Composable
internal fun TranscriptionModeNote(preferences: AppPreferences, updateTrigger: Int) {
    val mode = remember(updateTrigger) { preferences.getTranscriptionMode() }
    // Always drawn (BabApps item 135): the merged "Transcription and summaries" card's one ⓘ opens the summary
    // requirements, so the mode note can no longer sit behind it as it did on the old "When to transcribe" card.
    androidx.compose.material3.Text(
        text = stringResource(transcriptionModeNoteRes(mode)),
        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
    // G10-F r2 (G-M1): automatic transcription that cannot run no longer keeps calls on the phone, so the user is told here,
    // where the mode is chosen. The engine check reads a file and the key store: off the main thread.
    // Live (r3, R2-M1): read again when the model's download or import work changes and when the screen resumes, so a model that
    // finishes installing, or a key set up elsewhere, clears it without leaving the screen.
    val context = LocalContext.current
    val resumes = remember { kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) { resumes.tryEmit(Unit) }
    val warning by remember(updateTrigger, mode) { TranscriptionCannotRunNote.flow(context, resumes) }
        .collectAsStateWithLifecycle(initialValue = null)
    warning?.let {
        androidx.compose.material3.Text(
            text = stringResource(it),
            style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
            color = androidx.compose.material3.MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
}

/** What the chosen transcription mode means in practice. */
internal fun transcriptionModeNoteRes(mode: TranscriptionMode): Int = when (mode) {
    TranscriptionMode.MANUAL -> R.string.transcription_note_manual
    TranscriptionMode.AFTER_EACH_CALL -> R.string.transcription_note_after_each_call
    TranscriptionMode.AUTOMATIC -> R.string.transcription_note_automatic
}

/** Bytes in a megabyte, for stating a model's download size. Shared with the wizard's own cost note. */
internal const val BYTES_PER_MB = 1_000_000L

/**
 * The tiers the picker lists for this language and selection — see [TranscriptionModelOffer]. Reads
 * which models are on the phone once per change of either key; it is a stat per catalogue entry.
 */
@Composable
internal fun rememberOfferedTranscriptionModels(language: String?, modelId: String): List<TranscriptionModel> {
    val context = LocalContext.current
    return remember(language, modelId) {
        val installedIds = ModelRepository.installedModels(context).map { it.id }.toSet()
        TranscriptionModelOffer.offered(language, modelId, installedIds)
    }
}

/**
 * The speech-model dropdown, listing the tiers in [offered] — every general tier, plus a
 * single-language one only where [TranscriptionModelOffer] says so.
 *
 * Extracted for the setup wizard, which offers the download and therefore has to let the user say
 * *which* model is being fetched — 190 MB against 874 MB is the difference between a minute and
 * several on a slow connection, and between gist Hebrew and clean Hebrew afterwards. Shared rather
 * than copied for the same reason as [TranscriptionModeField]: the row that starts the download
 * reads this setting, so two dropdowns writing it would be two chances to disagree about what is
 * being downloaded.
 *
 * @param modelId The stored id; anything unrecognised falls back to [TranscriptionModel.DEFAULT].
 * @param offered From [rememberOfferedTranscriptionModels]; always holds every general tier, so DEFAULT.
 */
@Composable
internal fun TranscriptionModelField(
    modelId: String,
    offered: List<TranscriptionModel>,
    onModelChange: (String) -> Unit
) {
    val modelOptions = offered.map {
        OptionItem(it.id, stringResource(TranscriptionLabels.titleOf(it)))
    }
    DropdownRow {
        M3DropdownField(
            label = stringResource(R.string.transcription_model_label),
            // DEFAULT, not `modelOptions.first()`. Every other reader of this preference —
            // TranscriptionWorker, HomeScreen, the wizard, the progress estimate — resolves an
            // unrecognised id to DEFAULT, and this one resolving it to whichever tier happens to be
            // declared first meant the dropdown could name a different model from the one that would
            // actually run. Harmless while nothing writes a bad id, and a silent trap the moment
            // something does; it also stopped being merely theoretical once the enum's first entry
            // and its DEFAULT were no longer one tier apart.
            selected = modelOptions.find { it.key == modelId }
                ?: modelOptions.first { it.key == TranscriptionModel.DEFAULT.id },
            options = modelOptions,
            onOptionSelected = { onModelChange(it.key) }
        )
    }
}

/**
 * The "Transcribe: manually / after each call / automatically" dropdown, with the cost warning that
 * guards the two automatic modes.
 *
 * Shared with the setup wizard rather than copied into it. The warning **is** the control here — a
 * hand-rolled second dropdown would be one edit away from persisting an automatic mode with nothing
 * said about what it costs, which is the same drift the hand-rolled offline toggle produced.
 *
 * @param onModeChange Called only once the choice is settled — i.e. after the warning is accepted,
 *   never on merely opening it. Callers persist AND reconcile `TranscriptionScheduler` from it.
 */
@Composable
internal fun TranscriptionModeField(
    mode: TranscriptionMode,
    onModeChange: (TranscriptionMode) -> Unit,
) {
    val modeOptions = TranscriptionMode.entries.map {
        OptionItem(it.key, stringResource(TranscriptionLabels.titleOf(it)))
    }

    // Turning an automatic mode ON is confirmed; turning it off never is. The cost being warned
    // about is the cost of it running, so there is nothing to warn about when stopping.
    var pendingAutoMode by remember { mutableStateOf<TranscriptionMode?>(null) }

    DropdownRow {
        M3DropdownField(
            label = stringResource(R.string.transcription_mode_label),
            selected = modeOptions.find { it.key == mode.key } ?: modeOptions.first(),
            options = modeOptions,
            onOptionSelected = { option ->
                val chosen = TranscriptionMode.fromKey(option.key)
                if (chosen != TranscriptionMode.MANUAL && chosen != mode) {
                    pendingAutoMode = chosen
                } else {
                    onModeChange(chosen)
                }
            }
        )
    }

    pendingAutoMode?.let { chosen ->
        AlertDialog(
            onDismissRequest = { pendingAutoMode = null },
            icon = { Icon(imageVector = Icons.Filled.BatteryChargingFull, contentDescription = null) },
            title = { Text(stringResource(R.string.transcription_warning_title)) },
            text = { Text(stringResource(R.string.transcription_warning_message)) },
            confirmButton = {
                TextButton(onClick = {
                    onModeChange(chosen)
                    pendingAutoMode = null
                }) {
                    Text(stringResource(R.string.transcription_warning_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingAutoMode = null }) {
                    Text(stringResource(R.string.general_cancel))
                }
            }
        )
    }
}

/**
 * The transcription-language dropdown, and the one thing a dropdown alone cannot say: that auto-detect
 * is not a neutral option.
 *
 * The hint appears only while auto-detect is selected. It is a warning about a state, not a label for
 * the control, and a line that sat under every language would read as a scold to the majority who never
 * chose auto-detect at all.
 *
 * Shared with the setup wizard for the same reason as [TranscriptionModeField]: the warning must not be
 * the half that a second copy forgets.
 *
 * @param language The pinned language, null meaning auto-detect.
 * @param onLanguageChange Given the new language, null meaning auto-detect.
 */
@Composable
internal fun TranscriptionLanguageField(
    language: String?,
    onLanguageChange: (String?) -> Unit,
    modelId: String? = null,
    isCloud: Boolean? = null,
) {
    DropdownRow {
        // The shared picker: sorted by translated name, with type-to-find (see TranscriptionLanguagePicker).
        TranscriptionLanguagePicker(
            label = stringResource(R.string.transcription_language_label),
            selectedKey = TranscriptionLanguageChoice.encode(language),
            onSelected = { key ->
                onLanguageChange(key.takeIf { k -> k != TranscriptionLabels.AUTO_DETECT_KEY })
            },
            modelId = modelId,
            isCloud = isCloud,
        )
        if (language == null) {
            // TinyASR detects the language itself, and needs each language's file; whisper's own detection has other limits.
            val prefs = AppPreferences(LocalContext.current)
            val onTinyAsr = !(isCloud ?: prefs.getTranscriptionService().isCloud) &&
                TranscriptionModel.fromId(modelId ?: prefs.getTranscriptionModelId())?.isTinyAsr == true
            HintText(stringResource(if (onTinyAsr) R.string.transcription_language_auto_hint_tinyasr else R.string.transcription_language_auto_hint))
        }
    }
}

/**
 * The warning under the mode note (G10-F r2, G-M1), or null: only when transcription would run on its own, it cannot ([blocker]),
 * and calls move to Drive only ([target] DRIVE), which then go without a transcript.
 */
internal fun transcriptionCannotRunNoteRes(
    blocker: com.baba.callvault.transcription.TranscriptionCanRun.Blocker?,
    target: com.baba.callvault.data.StorageTarget,
    mode: TranscriptionMode,
): Int? {
    if (mode == TranscriptionMode.MANUAL || target != com.baba.callvault.data.StorageTarget.DRIVE) return null
    return when (blocker) {
        null -> null
        com.baba.callvault.transcription.TranscriptionCanRun.Blocker.MODEL_MISSING -> R.string.transcription_cannot_run_model_drive
        com.baba.callvault.transcription.TranscriptionCanRun.Blocker.CLOUD_NOT_SET_UP -> R.string.transcription_cannot_run_cloud_drive
        com.baba.callvault.transcription.TranscriptionCanRun.Blocker.MODEL_DOWNLOAD_WAITING_FOR_WIFI -> R.string.transcription_cannot_run_download_wifi_drive
        com.baba.callvault.transcription.TranscriptionCanRun.Blocker.MODEL_DOWNLOAD_RETRYING -> R.string.transcription_cannot_run_download_retry_drive
    }
}
