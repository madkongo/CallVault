/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.data.settings.SettingsImportPlan

/**
 * The Settings import question (G09-A, design §2.3). Settings that make the app delete more than it does now are named, and
 * the user can import everything or everything except those. [onImport] gets the keys to leave out.
 */
@Composable
internal fun SettingsImportDialog(plan: SettingsImportPlan, onImport: (skipKeys: Set<String>) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    val stricter = plan.deleting.isNotEmpty()
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.settings_import_confirm_title)) },
        text = {
            Column {
                Text(stringResource(R.string.g09_import_confirm_text))
                if (stricter) {
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.g09_import_deleting_heading), style = MaterialTheme.typography.titleSmall)
                    plan.deleting.forEach { Text(deletingLineText(context, it)) }
                }
            }
        },
        confirmButton = {
            Column {
                TextButton(onClick = { onImport(emptySet()) }) {
                    Text(stringResource(if (stricter) R.string.g09_import_apply_all else R.string.settings_import_confirm_apply))
                }
                if (stricter) {
                    TextButton(onClick = { onImport(plan.strictKeys) }) { Text(stringResource(R.string.g09_import_apply_without)) }
                }
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.general_cancel)) } },
    )
}
