/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.system.storage.repair.OriginalActionWorker
import com.baba.callvault.system.storage.repair.RepairOriginals
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.theme.LocalCvBrand
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The player's "Repair it" (G02-E2, design §5c): shown only when this recording would not open AND a header-only box walk says it is
 * an MP4 cut off before its index (a 2.5.1 file). The tap queues the repair in the serial worker and is the user's consent to read a
 * copy that is not on this phone; nothing is repaired here. The original is never changed.
 */
@Composable
internal fun RepairItCard(item: RecordingItem, playback: RecordingPlaybackController.PlaybackState) {
    val context = LocalContext.current
    val failed = playback.activeUri == item.uri && playback.phase == RecordingPlaybackController.Phase.ERROR
    if (!failed) return
    val cutOff by produceState<Boolean?>(initialValue = null, item.uri) {
        value = withContext(Dispatchers.IO) { com.baba.callvault.utils.runCatchingSuspend { RepairOriginals.cutOffCheck(context, item.uri.toString()) }.getOrDefault(false) }
    }
    var queued by rememberSaveable(item.displayName) { mutableStateOf(false) }
    if (cutOff != true) return
    val accent = LocalCvBrand.current.warning
    CvCard(color = accent.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        Text(stringResource(R.string.repair_it_title), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        if (queued) {
            Text(stringResource(R.string.repair_it_queued), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            TextButton(onClick = {
                OriginalActionWorker.run(context, item.displayName, OriginalActionWorker.ACTION_REPAIR, item.uri.toString())
                queued = true
            }) { Text(stringResource(R.string.repair_it_action)) }
        }
    }
}

/**
 * The Home card's rows for 2.5.1 originals (G02-E2, design §5c, §5e): a repair that failed (Try again), data that could not be moved
 * (OK), and a "(repaired)" copy to check (Sounds right) whose unplayable original is still kept (Delete the unplayable original).
 * Reads run on IO; each tap runs in its own worker, so it finishes even if Home is left.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun RepairedOriginalsCard(refreshKey: Any) {
    val context = LocalContext.current
    var reload by rememberSaveable { mutableIntStateOf(0) }
    val rows by produceState(initialValue = emptyList<RepairOriginals.Row>(), refreshKey, reload) {
        for (delayMs in if (reload == 0) longArrayOf(0L) else longArrayOf(0L, 1_000L, 3_000L)) {
            kotlinx.coroutines.delay(delayMs)
            value = withContext(Dispatchers.IO) { com.baba.callvault.utils.runCatchingSuspend { RepairOriginals.state(context) }.getOrDefault(emptyList()) }
        }
    }
    if (rows.isEmpty()) return
    // The dialogs remember the original's name, which survives a rotation; the row is looked up again from the list.
    var confirmDeleteName by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmRightName by rememberSaveable { mutableStateOf<String?>(null) }
    val confirmDelete = rows.firstOrNull { it.originalName == confirmDeleteName && it.hasCopies }
    val confirmRight = rows.firstOrNull { it.originalName == confirmRightName }
    fun act(row: RepairOriginals.Row, action: String) {
        OriginalActionWorker.run(context, row.originalName, action)
        reload++
    }
    val accent = LocalCvBrand.current.warning
    CvCard(color = accent.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        Column {
            Text(stringResource(R.string.unrepaired_card_title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            rows.forEach { r ->
                Spacer(Modifier.height(8.dp))
                val repaired = r.repairedName.orEmpty()
                val text = when (r.kind) {
                    RepairOriginals.Kind.FAILED -> stringResource(R.string.original_row_failed, r.originalName)
                    RepairOriginals.Kind.KEPT_BOTH -> stringResource(R.string.original_row_kept_both, r.originalName)
                    RepairOriginals.Kind.UNVERIFIED -> stringResource(R.string.original_row_unverified, r.originalName, repaired)
                    RepairOriginals.Kind.PARTIAL -> stringResource(R.string.original_row_partial, r.originalName, repaired)
                    RepairOriginals.Kind.CONFIRMED -> stringResource(R.string.original_row_confirmed, r.originalName, repaired)
                }
                Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 2.dp)) {
                    when (r.kind) {
                        RepairOriginals.Kind.FAILED ->
                            TextButton(onClick = { act(r, OriginalActionWorker.ACTION_RETRY) }) { Text(stringResource(R.string.unrepaired_action_retry)) }
                        RepairOriginals.Kind.KEPT_BOTH ->
                            TextButton(onClick = { act(r, OriginalActionWorker.ACTION_OK) }) { Text(stringResource(android.R.string.ok)) }
                        RepairOriginals.Kind.UNVERIFIED, RepairOriginals.Kind.PARTIAL ->
                            TextButton(onClick = { confirmRightName = r.originalName }) { Text(stringResource(R.string.unrepaired_action_sounds_right)) }
                        RepairOriginals.Kind.CONFIRMED -> Unit
                    }
                    if (r.hasCopies) {
                        TextButton(onClick = { confirmDeleteName = r.originalName }) { Text(stringResource(R.string.original_action_delete)) }
                    }
                }
            }
        }
    }
    confirmRight?.let { r ->
        AlertDialog(
            onDismissRequest = { confirmRightName = null },
            text = { Text(stringResource(R.string.original_sounds_right_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmRightName = null
                    act(r, OriginalActionWorker.ACTION_SOUNDS_RIGHT)
                    // "Sounds right" then offers the original's delete (design §5c).
                    if (r.hasCopies) confirmDeleteName = r.originalName
                }) { Text(stringResource(R.string.unrepaired_action_sounds_right)) }
            },
            dismissButton = { TextButton(onClick = { confirmRightName = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
    confirmDelete?.let { r ->
        AlertDialog(
            onDismissRequest = { confirmDeleteName = null },
            text = { Text(stringResource(R.string.original_delete_body)) },
            confirmButton = { TextButton(onClick = { confirmDeleteName = null; act(r, OriginalActionWorker.ACTION_DELETE_ORIGINAL) }) { Text(stringResource(R.string.original_action_delete)) } },
            dismissButton = { TextButton(onClick = { confirmDeleteName = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}
