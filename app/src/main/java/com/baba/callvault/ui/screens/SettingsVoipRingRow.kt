/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Groups
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.services.recording.VoipRingListenerAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * W3-G08 §5.3 (N2-076): shown under "Record app calls" when the user turned CallVault's notification access off by hand. It is left off, not
 * re-approved behind their back; this row is the way to allow it again. The state is read off the main thread, and an unreadable system shows nothing.
 */
@Composable
internal fun AllowRingListenerAgain(enabled: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableStateOf(0) }
    val leftOff by produceState(false, enabled, refresh) {
        value = enabled && withContext(Dispatchers.IO) { VoipRingListenerAccess.isLeftOff(context) }
    }
    if (!leftOff) return
    NavigationRow(
        icon = Icons.Filled.Groups,
        label = stringResource(R.string.voip_ring_left_off_label),
        value = stringResource(R.string.voip_ring_left_off_value),
        onClick = {
            scope.launch {
                withContext(Dispatchers.IO) { VoipRingListenerAccess.allowAgain(context) }
                refresh++
            }
        },
        keepSupportingInline = true,
        valueColor = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

