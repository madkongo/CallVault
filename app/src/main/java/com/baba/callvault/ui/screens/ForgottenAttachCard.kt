/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.ui.screens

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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.data.recordings.ForgottenMatcher
import com.baba.callvault.data.recordings.ForgottenRecordings
import com.baba.callvault.ui.common.CvCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "A transcript from a renamed recording may belong here" for the recording [displayName], with Attach and No. Needs no
 * notification permission. The data moves only on Attach; No is the only way the offer is dropped for good.
 */
@Composable
internal fun ForgottenAttachCard(displayName: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember(displayName) { mutableStateOf(AttachCardState()) }
    LaunchedEffect(displayName) {
        val found = withContext(Dispatchers.IO) { com.baba.callvault.utils.runCatchingSuspend { ForgottenRecordings.pendingFor(context, displayName) }.getOrNull() }
        state = AttachCardModel.found(found)
    }
    val match = state.offer ?: return
    CvCard(contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.forgotten_attach_card), style = MaterialTheme.typography.bodyMedium)
            state.refusalText?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = {
                    scope.launch {
                        // The card goes only when the attach really happened; a refusal keeps it, with the reason (N2-065).
                        val result = withContext(Dispatchers.IO) { ForgottenRecordings.attach(context, match.forgotten.key, match.to.name) }
                        state = AttachCardModel.afterAttach(state, result)
                    }
                }) { Text(stringResource(R.string.forgotten_attach_action)) }
                TextButton(onClick = {
                    state = AttachCardState()
                    scope.launch(Dispatchers.IO) { ForgottenRecordings.decline(context, match.forgotten.key, match.to.name) }
                }) { Text(stringResource(R.string.forgotten_attach_decline)) }
            }
        }
    }
}
