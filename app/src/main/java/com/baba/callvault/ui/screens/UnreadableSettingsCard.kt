/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baba.callvault.R
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.settings.DeletingSettings
import com.baba.callvault.data.settings.FreezeTapRequests
import com.baba.callvault.data.settings.FreezeWindowJudge
import com.baba.callvault.data.settings.SettingsCardActions
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.viewmodels.UnreadableSettingsViewModel

/**
 * Home card (G09-A H1 + F2): settings this version could not read, and the paused backups and clean-up. Nothing here is a flag:
 * the rows come from the stored values and the card is gone when they all read cleanly and no window waits for an answer.
 * A call is deleted only by the user's own Delete tap in the review list; nothing is deleted or excluded on its own.
 */
@Composable
internal fun UnreadableSettingsCard(
    recordings: List<RecordingItem>,
    onDelete: (RecordingItem) -> Unit,
    model: UnreadableSettingsViewModel = viewModel(),
) {
    val state by model.state.collectAsStateWithLifecycle()
    val judgement by model.judgement.collectAsStateWithLifecycle()
    val failed by model.writeFailed.collectAsStateWithLifecycle()
    val freeze = state.freeze
    val context = LocalContext.current
    LaunchedEffect(freeze, recordings) {
        if (freeze is SettingsCardActions.Freeze.Unreviewed) model.judge(freeze.sinceMs, freeze.untilMs)
    }
    if (state.isEmpty) return
    var confirmingKey by rememberSaveable { mutableStateOf<String?>(null) }
    CvCard(contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            freeze?.let { FreezeRows(it, judgement, recordings, onDelete, model) }
            if (state.unreadable.isNotEmpty()) {
                Text(stringResource(R.string.g09_unreadable_title), style = MaterialTheme.typography.titleSmall)
                state.unreadable.forEach { item ->
                    Text(stringResource(R.string.g09_unreadable_row, labelOf(item.key)), style = MaterialTheme.typography.bodyMedium)
                    // A deleting value is shown before it can be used: "<setting>: <safe> -> <stored value>" (design 3.4).
                    val line = DeletingSettings.useLine(item.key, item.reading)
                    if (line != null) Text(deletingLineText(context, line), style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // Only a value that deletes by itself (with its line) or a harmless one gets "Use"; the link deletes nothing and has none.
                        if (item.reading != null && (!item.deleting || line != null)) {
                            TextButton(onClick = { if (item.deleting) confirmingKey = item.key else model.use(item) }) {
                                Text(stringResource(R.string.g09_unreadable_use))
                            }
                        }
                        TextButton(onClick = { model.keep(item) }) { Text(stringResource(R.string.g09_unreadable_keep)) }
                    }
                }
            }
            if (failed) Text(stringResource(R.string.g09_card_write_failed), style = MaterialTheme.typography.bodyMedium)
        }
    }
    state.unreadable.firstOrNull { it.key == confirmingKey }?.let { item ->
        AlertDialog(
            onDismissRequest = { confirmingKey = null },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DeletingSettings.useLine(item.key, item.reading)?.let { Text(deletingLineText(context, it)) }
                    Text(stringResource(R.string.g09_unreadable_confirm))
                }
            },
            confirmButton = { TextButton(onClick = { confirmingKey = null; model.use(item) }) { Text(stringResource(R.string.g09_unreadable_use)) } },
            dismissButton = { TextButton(onClick = { confirmingKey = null }) { Text(stringResource(R.string.g09_unreadable_keep)) } },
        )
    }
}

/**
 * The card's current freeze row as a dialog, opened by a tap on Share, Transcribe, Summarise or Join while the distribution is paused
 * (G09-A F2, design 3.5). It shows the same rows and the same buttons as the card; it closes itself when the answer lifts the pause.
 * Nothing is started by the tap, and nothing is decided here that the card would not decide.
 */
@Composable
internal fun FreezeDialogHost(
    recordings: List<RecordingItem>,
    onDelete: (RecordingItem) -> Unit,
    model: UnreadableSettingsViewModel = viewModel(),
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val state by model.state.collectAsStateWithLifecycle()
    val judgement by model.judgement.collectAsStateWithLifecycle()
    val failed by model.writeFailed.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Listens only while RESUMED: a tap with the app in the background is not "heard", so its caller shows the toast. A tap that
    // is heard but finds nothing to ask (the state is stale) shows the same toast, never a silent nothing.
    LaunchedEffect(lifecycle) {
        FreezeTapRequests.collectWhileResumed(lifecycle) {
            if (model.refreshNow().freeze != null) open = true
            else Toast.makeText(context.applicationContext, R.string.g09_frozen_toast, Toast.LENGTH_LONG).show()
        }
    }
    val freeze = state.freeze
    LaunchedEffect(freeze, recordings) {
        if (freeze is SettingsCardActions.Freeze.Unreviewed) model.judge(freeze.sinceMs, freeze.untilMs)
    }
    if (!open || freeze == null) return
    AlertDialog(
        onDismissRequest = { open = false },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FreezeRows(freeze, judgement, recordings, onDelete, model)
                if (failed) Text(stringResource(R.string.g09_card_write_failed), style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.general_close)) } },
    )
}

@Composable
private fun FreezeRows(
    freeze: SettingsCardActions.Freeze,
    judgement: FreezeWindowJudge.Judgement?,
    recordings: List<RecordingItem>,
    onDelete: (RecordingItem) -> Unit,
    model: UnreadableSettingsViewModel,
) {
    when (freeze) {
        is SettingsCardActions.Freeze.FilterUnknown -> {
            Text(stringResource(R.string.g09_freeze_filter_text), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = model::recordEveryone) { Text(stringResource(R.string.g09_freeze_record_everyone)) }
        }
        is SettingsCardActions.Freeze.Unreviewed -> WindowRows(judgement, recordings, onDelete, model)
        SettingsCardActions.Freeze.Corrupt -> {
            Text(stringResource(R.string.g09_freeze_corrupt_text), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = model::resumeCorrupt) { Text(stringResource(R.string.g09_freeze_keep_all)) }
        }
    }
}

/** The list reads again: the calls recorded meanwhile are sorted, and the user decides about the ones that need a look. */
@Composable
private fun WindowRows(
    judgement: FreezeWindowJudge.Judgement?,
    recordings: List<RecordingItem>,
    onDelete: (RecordingItem) -> Unit,
    model: UnreadableSettingsViewModel,
) {
    var reviewing by rememberSaveable { mutableStateOf(false) }
    var deletingName by rememberSaveable { mutableStateOf<String?>(null) }
    if (judgement == null) {
        Text(stringResource(R.string.g09_freeze_reviewed_text), style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = model::keepAll) { Text(stringResource(R.string.g09_freeze_keep_all)) }
        return
    }
    val total = judgement.wouldRecord + judgement.wouldSkip.size + judgement.cantTell.size
    val toLookAt = judgement.wouldSkip.size + judgement.cantTell.size
    if (!judgement.needsReview) {
        Text(stringResource(R.string.g09_review_none, total), style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = model::keepAll) { Text(stringResource(R.string.g09_review_done_only)) }
        return
    }
    Text(stringResource(R.string.g09_review_summary, total, toLookAt), style = MaterialTheme.typography.bodyMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { reviewing = true }) { Text(stringResource(R.string.g09_review_button)) }
        TextButton(onClick = model::keepAll) { Text(stringResource(R.string.g09_freeze_keep_all)) }
    }
    if (reviewing) ReviewDialog(judgement, deletable = recordings.mapTo(HashSet()) { it.displayName }, onDeleteTap = { deletingName = it }, onDone = { reviewing = false; model.keepAll() }, onClose = { reviewing = false })
    recordings.firstOrNull { it.displayName == deletingName }?.let { item ->
        AlertDialog(
            onDismissRequest = { deletingName = null },
            title = { Text(stringResource(R.string.home_delete_confirm_title)) },
            text = { Text(stringResource(R.string.home_delete_confirm_message, item.displayName)) },
            confirmButton = { TextButton(onClick = { deletingName = null; onDelete(item) }) { Text(stringResource(R.string.g09_review_delete)) } },
            dismissButton = { TextButton(onClick = { deletingName = null }) { Text(stringResource(R.string.general_cancel)) } },
        )
    }
}

@Composable
private fun ReviewDialog(
    judgement: FreezeWindowJudge.Judgement,
    deletable: Set<String>,
    onDeleteTap: (String) -> Unit,
    onDone: () -> Unit,
    onClose: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.g09_review_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(judgement.wouldSkip, key = { "s:" + it.name }) { call -> ReviewRow(call.name, R.string.g09_review_tag_skip, call.name in deletable, onDeleteTap) }
                    items(judgement.cantTell, key = { "u:" + it.name }) { call -> ReviewRow(call.name, R.string.g09_review_tag_unsure, call.name in deletable, onDeleteTap) }
                }
                Text(stringResource(R.string.g09_review_done_note), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text(stringResource(R.string.g09_review_done)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.general_close)) } },
    )
}

@Composable
private fun ReviewRow(name: String, tag: Int, canDelete: Boolean, onDeleteTap: (String) -> Unit) {
    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(tag), style = MaterialTheme.typography.bodySmall)
        }
        if (canDelete) TextButton(onClick = { onDeleteTap(name) }) { Text(stringResource(R.string.g09_review_delete)) }
    }
}

/** The real Settings row label when the key has one, else the key's own id, spoken. */
@Composable
private fun labelOf(key: String): String =
    SettingLabels.of(key)?.let { stringResource(it) } ?: key.replace('_', ' ').replaceFirstChar { it.uppercase() }
