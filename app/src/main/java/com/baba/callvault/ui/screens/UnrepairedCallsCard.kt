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
import com.baba.callvault.system.storage.repair.RepairState
import com.baba.callvault.system.storage.repair.UnrepairedActionWorker
import com.baba.callvault.system.storage.repair.UnrepairedRecordings
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.theme.LocalCvBrand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Cut-off calls awaiting the user (G02-E §5e): one row per raw the repair kept. "Save raw file anyway" for one that could not be
 * repaired; "Try again"; "Sounds right" for a repair made from the audio alone, the only action that deletes a kept raw. Shown under
 * the waiting card while any row exists. Reads run on IO; each action runs in its own worker, so once tapped it finishes even if Home is left.
 * The open owner question R7 ("Try at 48 kHz") would add a row action here; not built.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun UnrepairedCallsCard(refreshKey: Any) {
    val context = LocalContext.current
    var reload by rememberSaveable { mutableIntStateOf(0) }
    val entries by produceState(initialValue = emptyList<UnrepairedRecordings.Entry>(), refreshKey, reload) {
        // Read now, and again shortly after an action (it runs in its own worker): a bounded few reads, never a poll.
        for (delayMs in if (reload == 0) longArrayOf(0L) else longArrayOf(0L, 1_000L, 3_000L)) {
            kotlinx.coroutines.delay(delayMs)
            value = withContext(Dispatchers.IO) { com.baba.callvault.utils.runCatchingSuspend { UnrepairedRecordings.state(context) }.getOrDefault(emptyList()) }
        }
    }
    if (entries.isEmpty()) return
    // The dialogs remember the raw's path, which survives a rotation; the entry is looked up again from the list.
    var confirmSavePath by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmRightPath by rememberSaveable { mutableStateOf<String?>(null) }
    val confirmSave = entries.firstOrNull { it.raw.absolutePath == confirmSavePath }
    val confirmRight = entries.firstOrNull { it.raw.absolutePath == confirmRightPath }
    fun act(e: UnrepairedRecordings.Entry, action: String) {
        UnrepairedActionWorker.run(context, e.raw, action)
        reload++
    }
    val accent = LocalCvBrand.current.warning
    val tinted = accent.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface)
    CvCard(color = tinted, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        Column {
            Text(stringResource(R.string.unrepaired_card_title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            val keptBytes = entries.sumOf { it.bytes }
            if (keptBytes > UnrepairedRecordings.KEPT_NOTICE_BYTES) {
                Text(
                    stringResource(R.string.unrepaired_kept_storage, android.text.format.Formatter.formatShortFileSize(context, keptBytes)),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
                )
            }
            entries.forEach { e ->
                Spacer(Modifier.height(8.dp))
                val text = when {
                    e.state == RepairState.UNVERIFIED -> R.string.unrepaired_row_unverified
                    e.state == RepairState.PARTIAL -> R.string.unrepaired_row_partial
                    e.state == RepairState.SAVED_RAW -> R.string.unrepaired_row_saved_raw
                    else -> R.string.unrepaired_row_failed
                }
                Text(stringResource(text, e.name), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 2.dp)) {
                    if (e.state.startsWith(RepairState.FAILED_PREFIX)) {
                        TextButton(onClick = { confirmSavePath = e.raw.absolutePath }) { Text(stringResource(R.string.unrepaired_action_save_raw)) }
                    }
                    if (e.state.startsWith(RepairState.FAILED_PREFIX) || e.state == RepairState.SAVED_RAW) {
                        TextButton(onClick = { act(e, UnrepairedActionWorker.ACTION_RETRY) }) { Text(stringResource(R.string.unrepaired_action_retry)) }
                    }
                    if (e.state == RepairState.UNVERIFIED || e.state == RepairState.PARTIAL) {
                        TextButton(onClick = { confirmRightPath = e.raw.absolutePath }) { Text(stringResource(R.string.unrepaired_action_sounds_right)) }
                    }
                }
            }
        }
    }
    confirmSave?.let { e ->
        AlertDialog(
            onDismissRequest = { confirmSavePath = null },
            text = { Text(stringResource(R.string.unrepaired_save_raw_body)) },
            confirmButton = { TextButton(onClick = { confirmSavePath = null; act(e, UnrepairedActionWorker.ACTION_SAVE_RAW) }) { Text(stringResource(R.string.unrepaired_action_save_raw)) } },
            dismissButton = { TextButton(onClick = { confirmSavePath = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
    confirmRight?.let { e ->
        AlertDialog(
            onDismissRequest = { confirmRightPath = null },
            text = { Text(stringResource(R.string.unrepaired_sounds_right_body)) },
            confirmButton = { TextButton(onClick = { confirmRightPath = null; act(e, UnrepairedActionWorker.ACTION_SOUNDS_RIGHT) }) { Text(stringResource(R.string.unrepaired_action_sounds_right)) } },
            dismissButton = { TextButton(onClick = { confirmRightPath = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}
