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
import com.baba.callvault.ui.viewmodels.UnMergeStuckCardViewModel

import com.baba.callvault.data.merge.MergeGuard
import com.baba.callvault.ui.common.RunStop
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts

@Composable
internal fun UnMergeStuckCard(model: UnMergeStuckCardViewModel = viewModel()) {
    val copies by model.copies.collectAsStateWithLifecycle()
    val unknown by model.unknown.collectAsStateWithLifecycle()
    val unreadable by MergeGuard.unreadable.collectAsStateWithLifecycle()
    val pending by RunStop.pending.collectAsStateWithLifecycle()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream"),model::save)
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.refresh() }
    if (unknown) Text(stringResource(R.string.copy_unknown))
    if (unreadable) Text(stringResource(R.string.run_card_unreadable))
    pending.forEach { record ->
        CvCard(color = MaterialTheme.colorScheme.errorContainer, contentPadding = PaddingValues(16.dp)) {
            Text(stringResource(R.string.run_interrupted))
            TextButton(onClick = { model.stop(record) }) { Text(stringResource(R.string.run_card_stop)) }
        }
    }
    copies.forEachIndexed { index, item ->
        CvCard(color = MaterialTheme.colorScheme.errorContainer, contentPadding = PaddingValues(16.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.copy_unfinished))
                TextButton(onClick = {
                    model.saving = item
                    save.launch("audio-${index+1}.bin")
                }) { Text(stringResource(R.string.save_unfinished)) }
            }
        }
    }
}
