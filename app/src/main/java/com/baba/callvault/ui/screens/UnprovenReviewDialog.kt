/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baba.callvault.R
import com.baba.callvault.ui.viewmodels.UnprovenReviewViewModel

/**
 * "Which of these are yours?" (BabApps #157): the catalogued files retention leaves alone because nothing proves CallVault wrote them.
 * Nothing is ticked at the start; the user ticks the files that are their CallVault recordings (select all / none are there for a big
 * list), and only those become eligible for automatic deletion. Cancel, or ticking nothing, changes nothing.
 */
@Composable
internal fun UnprovenReviewDialog(onClose: () -> Unit, onChanged: () -> Unit, model: UnprovenReviewViewModel = viewModel()) {
    LaunchedEffect(Unit) { model.load() }
    val items = model.items.collectAsStateWithLifecycle().value
    val ticked = model.ticked.collectAsStateWithLifecycle().value
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.g16d_unproven_title)) },
        text = {
            Column {
                Text(stringResource(R.string.g16d_unproven_explain), style = MaterialTheme.typography.bodySmall)
                when {
                    items == null -> Text(stringResource(R.string.g16d_unproven_unreadable), Modifier.padding(top = 8.dp))
                    items.isEmpty() -> Text(stringResource(R.string.g16d_unproven_none), Modifier.padding(top = 8.dp))
                    else -> {
                        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = model::tickAll) { Text(stringResource(R.string.g16d_unproven_select_all)) }
                            TextButton(onClick = model::tickNone) { Text(stringResource(R.string.g16d_unproven_select_none)) }
                        }
                        LazyColumn(Modifier.heightIn(max = 320.dp)) {
                            items(items, key = { it.displayName }) { item ->
                                Row(
                                    Modifier.fillMaxWidth().clickable { model.toggle(item.displayName) },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(checked = item.displayName in ticked, onCheckedChange = { model.toggle(item.displayName) })
                                    Column {
                                        Text(item.displayName, style = MaterialTheme.typography.bodyMedium)
                                        Text(Formatter.formatShortFileSize(context, item.sizeBytes), style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = ticked.isNotEmpty(),
                onClick = { model.confirm { onChanged() }; onClose() },
            ) { Text(stringResource(R.string.g16d_unproven_confirm)) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.general_cancel)) } },
    )
}
