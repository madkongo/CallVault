/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baba.callvault.R
import com.baba.callvault.data.userdata.PausedFolder
import com.baba.callvault.system.PersistentFolderPickerContract
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.viewmodels.FolderPausedCardViewModel

/**
 * Red card: clean-up is paused for N calls because a configured folder cannot be read, to protect starred calls (BabApps #431 round 4).
 * One card per paused folder. "Choose folder again" opens the picker for that slot; the Drive folder can also be removed. The device
 * recordings folder is never offered for removal.
 */
@Composable
internal fun FolderPausedCard(model: FolderPausedCardViewModel = viewModel()) {
    val paused by model.paused.collectAsStateWithLifecycle()
    val refused by model.refused.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.refresh() }
    val refusalText = refused?.let { stringResource(it) }
    LaunchedEffect(refusalText) {
        refusalText?.let {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
            model.refusalShown()
        }
    }
    paused.forEach { folder -> PausedFolderCard(folder, model) }
}

@Composable
private fun PausedFolderCard(folder: PausedFolder, model: FolderPausedCardViewModel) {
    val picker = rememberLauncherForActivityResult(PersistentFolderPickerContract()) { uri -> if (uri != null) model.reconnect(folder.isDriveFolder, uri) }
    CvCard(color = MaterialTheme.colorScheme.errorContainer, contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(if (folder.isDriveFolder) R.string.paused_card_drive else R.string.paused_card_device, folder.openCalls),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { picker.launch(null) }) { Text(stringResource(R.string.paused_choose_again)) }
                if (folder.isDriveFolder) TextButton(onClick = model::removeDriveFolder) { Text(stringResource(R.string.paused_remove)) }
            }
        }
    }
}
