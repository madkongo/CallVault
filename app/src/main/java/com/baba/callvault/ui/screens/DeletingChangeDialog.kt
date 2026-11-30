/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.ui.common.OptionItem
import com.baba.callvault.data.RetentionPeriod

/** The question asked before a Settings change that deletes more (G09-B, design 3.2). Cancel and outside-tap apply nothing. */
@Composable
internal fun DeletingChangeDialog(change: PendingDeletingChange, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(change.titleRes)) },
        text = { Text(stringResource(change.messageRes)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(change.confirmRes)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.general_cancel)) } },
    )
}

/**
 * The retention periods as options. A stored period that is not a preset (an import or an older build can leave 45)
 * is offered as itself, so the row never says "Keep forever" while the sweep deletes at 45 days (N2-023).
 */
@Composable
internal fun retentionPeriodOptions(storedDays: Int): List<OptionItem> {
    val base = RetentionPeriod.entries.map { OptionItem(it.days.toString(), stringResource(it.labelRes)) }
    val key = StoredOption.keyOf(storedDays.toLong())
    if (base.any { it.key == key }) return base
    return StoredOption.withStored(base, key, pluralStringResource(R.plurals.g09_retention_days, storedDays, storedDays))
}
