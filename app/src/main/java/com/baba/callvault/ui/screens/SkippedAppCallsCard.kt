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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baba.callvault.R
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.viewmodels.SkippedAppCallsCardViewModel

/**
 * Home rows for app calls not recorded on purpose (G03-A, BabApps #433 comment 1): one per switched-off app that had a
 * call skipped in the last 7 days, with Turn on and Keep off; and, once, the note for a phone where CallVault cannot tell
 * which app a call belongs to (§2.6), shown only to a user who has an app switched off.
 */
@Composable
internal fun SkippedAppCallsCard(model: SkippedAppCallsCardViewModel = viewModel()) {
    val rows by model.rows.collectAsStateWithLifecycle()
    val unreadable by model.showUnreadable.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.refresh() }
    rows.forEach { row ->
        CvCard(color = MaterialTheme.colorScheme.surfaceVariant, contentPadding = PaddingValues(16.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.home_skipped_app_call, row.label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { model.turnOn(row.pkg) }) { Text(stringResource(R.string.home_skipped_app_call_turn_on)) }
                    TextButton(onClick = { model.keepOff(row.pkg) }) { Text(stringResource(R.string.home_skipped_app_call_keep_off)) }
                }
            }
        }
    }
    if (unreadable) {
        CvCard(color = MaterialTheme.colorScheme.surfaceVariant, contentPadding = PaddingValues(16.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.home_app_identity_unreadable),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = model::dismissUnreadable) { Text(stringResource(R.string.settings_info_got_it)) }
            }
        }
    }
}
