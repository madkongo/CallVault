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
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.baba.callvault.R
import com.baba.callvault.data.merge.MergeOffers
import com.baba.callvault.ui.viewmodels.HomeViewModel
import com.baba.callvault.ui.viewmodels.messageId
import kotlinx.coroutines.launch

/** Each return to Home needs new evidence. Never restore a button from saved state. */
@Composable
internal fun HomeMergeResult(model: HomeViewModel) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateFlow.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)
    if (state != Lifecycle.State.RESUMED) return
    val pending by MergeOffers.pending.collectAsStateWithLifecycle()
    val offer = pending.firstOrNull() ?: return
    val context = LocalContext.current
    key(offer) {
        val action by produceState<Int?>(null) {
            model.refresh()
            value = offer.display(context.applicationContext)?.messageId() ?: 0
        }
        val close = { MergeOffers.close(offer) }
        AlertDialog(
            onDismissRequest = close,
            title = { Text(if (offer.split) pluralStringResource(R.plurals.created_parts,offer.count,offer.count)
                else stringResource(R.string.merge_progress_done)) },
            text = { action?.takeIf { it != 0 }?.let { Text(stringResource(it)) } },
            confirmButton = {
                if (action == 0) TextButton(onClick = {
                    model.viewModelScope.launch { model.moveCreatedSelection(offer) }
                }) {
                    Text(stringResource(if (offer.split) R.string.merge_move_join else R.string.merge_move_originals))
                }
            },
            dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.general_close)) } },
        )
    }
}
