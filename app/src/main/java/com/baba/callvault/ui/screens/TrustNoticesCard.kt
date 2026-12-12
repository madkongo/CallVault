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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.baba.callvault.R
import com.baba.callvault.server.TrustNotices
import com.baba.callvault.ui.common.CvCard

/**
 * What the user is told about the recorder's trust on Home (W3-G13 §17.3): a blocked foreign recorder (once a day, dismissible), the status row while the
 * recorder runs without its start key, and why a start did not go ahead. Nothing shows when the state is clean. The cause is also always in the log.
 */
@Composable
internal fun TrustNoticesCard() {
    val state by TrustNotices.state.collectAsStateWithLifecycle()
    val rows = TrustNotices.rows(state, System.currentTimeMillis())
    if (rows.isEmpty()) return
    CvCard(color = MaterialTheme.colorScheme.errorContainer, contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            rows.forEach { row ->
                Text(
                    text = stringResource(textOf(row)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                if (row == TrustNotices.Row.BLOCKED_RECORDER) {
                    Row { TextButton(onClick = TrustNotices::dismissBlocked) { Text(stringResource(R.string.general_close)) } }
                }
            }
        }
    }
}

internal fun textOf(row: TrustNotices.Row): Int = when (row) {
    TrustNotices.Row.BLOCKED_RECORDER -> R.string.g13c_blocked_recorder_notice
    TrustNotices.Row.KEY_CHANNEL_FAILED -> R.string.g13c_key_channel_failed_row
    TrustNotices.Row.IDENTITY_CHECK_TIMEOUT -> R.string.g13c_identity_timeout_notice
    TrustNotices.Row.RECORDER_REFUSED_CALLER -> R.string.g13c_recorder_refused_caller
}
