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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baba.callvault.R
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.common.UnMergeParked
import com.baba.callvault.ui.viewmodels.UnMergeStuckCardViewModel

/**
 * Red card: an un-merge could not be finished and the app gave up on it (BabApps #582, round 4). It says what is kept, in the words of the
 * state the recording is really in, and offers "Try again". One card per parked un-merge; it shows whatever the state of the notification.
 */
@Composable
internal fun UnMergeStuckCard(model: UnMergeStuckCardViewModel = viewModel()) {
    val stuck by model.stuck.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.refresh() }
    stuck.forEach { item ->
        CvCard(color = MaterialTheme.colorScheme.errorContainer, contentPadding = PaddingValues(16.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = UnMergeParked.text(context, item),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (item.row != UnMergeParked.Row.DAMAGED) {
                        val again = item.row == UnMergeParked.Row.PARKED || item.row == UnMergeParked.Row.UNREADABLE
                        TextButton(onClick = { model.retry(item) }) {
                            Text(stringResource(if (again) R.string.unmerge_card_retry else R.string.run_card_finish_now))
                        }
                    }
                    if (item.row != UnMergeParked.Row.UNREADABLE) {
                        TextButton(onClick = { model.stop(item) }) { Text(stringResource(R.string.run_card_stop)) }
                    }
                }
            }
        }
    }
}
