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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.data.SchemaGuard
import com.baba.callvault.ui.common.NewerDataGate

/**
 * The "newer data" card (G17-C, design W3-G17 §14.1 and design review r2 M5-2), drawn by both activities INSTEAD of the app when a
 * database was written by a newer CallVault. It promises only what is true: nothing was deleted (the guard opens nothing for
 * writing), calls are still recorded to the folder (the publishers keep running), and the newer build shows everything again (the
 * file is intact).
 *
 * HELD (r2 M2/M3) draws the same card with its own words: the files were left exactly as they are; "Try again" reads them again.
 *
 * The way out when the newer build cannot be had again is the user's own tap: "Put this data aside and start a new library", behind
 * a confirm that says what is hidden and how it could come back. Stateless apart from the dialog flag (saveable); the work runs in
 * the activity, never in this composition's scope.
 */
@Composable
fun NewerDataScreen(
    state: NewerDataGate.State.Card,
    isPreparingReport: Boolean,
    isSettingAside: Boolean,
    onOpenReleases: () -> Unit,
    onCheckForUpdates: () -> Unit,
    onTryAgain: () -> Unit,
    onSendReport: () -> Unit,
    onSetAside: (Set<SchemaGuard.Db>) -> Unit,
) {
    val held = state as? NewerDataGate.State.Held
    val dbs: Set<SchemaGuard.Db> = held?.dbs ?: (state as? NewerDataGate.State.Newer)?.dbs?.keys.orEmpty()
    // Pinned (Q9): the confirm acts on exactly the databases it was opened for, by name, and survives a rotation.
    var confirmingFor by rememberSaveable { mutableStateOf<List<String>?>(null) }
    Surface(modifier = Modifier.fillMaxSize().testTag("newer_data_card"), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val newer = state as? NewerDataGate.State.Newer
            Text(stringResource(if (held != null) R.string.newer_data_held_title else R.string.newer_data_title), style = MaterialTheme.typography.headlineSmall)
            Text(
                text = when {
                    held != null -> stringResource(R.string.newer_data_held_body)
                    newer?.savedBy != null -> stringResource(R.string.newer_data_body, newer.savedBy)
                    else -> stringResource(R.string.newer_data_body_no_version)
                },
                style = MaterialTheme.typography.bodyLarge,
            )
            Spacer(Modifier.height(8.dp))
            if (held != null) {
                Button(onClick = onTryAgain, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.unrepaired_action_retry)) }
            } else {
                Button(onClick = onOpenReleases, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.newer_data_releases)) }
                OutlinedButton(onClick = onCheckForUpdates, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.newer_data_check)) }
            }
            OutlinedButton(onClick = onSendReport, enabled = !isPreparingReport, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (isPreparingReport) R.string.setup_report_preparing else R.string.newer_data_report))
            }
            Spacer(Modifier.height(16.dp))
            TextButton(onClick = { confirmingFor = dbs.map { it.name } }, enabled = !isSettingAside, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.newer_data_set_aside))
            }
        }
    }
    val pinned = confirmingFor
    if (pinned != null) {
        AlertDialog(
            onDismissRequest = { confirmingFor = null },
            title = { Text(stringResource(R.string.newer_data_set_aside_title)) },
            text = { Text(stringResource(R.string.newer_data_set_aside_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmingFor = null
                    onSetAside(pinned.mapNotNull { name -> SchemaGuard.Db.entries.firstOrNull { it.name == name } }.toSet())
                }) { Text(stringResource(R.string.newer_data_set_aside_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmingFor = null }) { Text(stringResource(R.string.general_cancel)) }
            },
        )
    }
}
