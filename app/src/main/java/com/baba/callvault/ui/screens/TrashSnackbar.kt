/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.baba.callvault.R
import com.baba.callvault.ui.viewmodels.HomeViewModel

/**
 * "Moved to trash · Undo" (#539 part C, design §1.3 step 2) after a trash from Home. One snackbar per batch ("12 calls moved to
 * trash"). Undo restores those names at once ([HomeViewModel.undoTrash], part B). Drawn by the router over Home, because Home's
 * sections each have their own scaffold and none of them owns a snackbar host.
 */
@Composable
fun TrashUndoSnackbar(viewModel: HomeViewModel, modifier: Modifier = Modifier) {
    val host = remember { SnackbarHostState() }
    val snack by viewModel.trashSnack.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(snack) {
        val shown = snack ?: return@LaunchedEffect
        if (shown.names.isEmpty()) {
            viewModel.dismissTrashSnack()
            return@LaunchedEffect
        }
        val message = if (shown.names.size == 1) context.getString(R.string.trash_snack_moved_one)
            else context.resources.getQuantityString(R.plurals.trash_snack_moved_many, shown.names.size, shown.names.size)
        val result = host.showSnackbar(
            message = message,
            actionLabel = context.getString(R.string.trash_snack_undo),
            duration = SnackbarDuration.Long,
        )
        if (result == SnackbarResult.ActionPerformed) viewModel.undoTrash(shown.names)
        viewModel.dismissTrashSnack()
    }
    SnackbarHost(host, modifier.navigationBarsPadding())
}
