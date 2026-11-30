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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baba.callvault.R
import com.baba.callvault.system.settings.TransferSnapshot
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.viewmodels.TransferCardViewModel

/**
 * Shown on a phone that received a settings snapshot from an old one; nothing is applied until the user says so. Stage 2 asks
 * about the old phone's settings that delete more than this phone's, in the same words as the Settings import dialog.
 */
@Composable
internal fun TransferCard(model: TransferCardViewModel = viewModel()) {
    val card by model.card.collectAsStateWithLifecycle()
    when (val shown = card) {
        TransferSnapshot.Card.Hidden -> Unit
        TransferSnapshot.Card.Offer -> TransferCardBody(R.string.transfer_card_text, emptyList()) {
            TextButton(onClick = model::use) { Text(stringResource(R.string.transfer_card_use)) }
            TextButton(onClick = model::dismiss) { Text(stringResource(R.string.transfer_card_dismiss)) }
        }
        is TransferSnapshot.Card.Deleting -> {
            val context = LocalContext.current
            TransferCardBody(R.string.g09_transfer_deleting_text, shown.lines.map { deletingLineText(context, it) }) {
                TextButton(onClick = { model.useDeleting(shown.lines) }) { Text(stringResource(R.string.g09_transfer_deleting_use)) }
                TextButton(onClick = model::keepThisPhone) { Text(stringResource(R.string.g09_transfer_deleting_keep)) }
            }
        }
        is TransferSnapshot.Card.Notice -> TransferCardBody(
            if (shown.unreadable) R.string.g09_transfer_deleting_unreadable else R.string.g09_transfer_expired, emptyList(),
        ) {
            TextButton(onClick = model::noticeSeen) { Text(stringResource(R.string.general_ok)) }
        }
    }
}

@Composable
private fun TransferCardBody(textRes: Int, lines: List<String>, buttons: @Composable () -> Unit) {
    CvCard(contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(textRes), style = MaterialTheme.typography.bodyMedium)
            lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { buttons() }
        }
    }
}
