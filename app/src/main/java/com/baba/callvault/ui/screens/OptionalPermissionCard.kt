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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.onboarding.OptionalPermissionCards
import com.baba.callvault.onboarding.SetupItem
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.theme.LocalCvBrand

/**
 * The amber card for a Call log or Contacts permission taken away after setup (N2-075, design W3-G08 §3.3). Nothing here is red: recording
 * goes on without it. "Allow" opens the repair form; "Don't ask again" is kept per item. The line says what the USER's own rules lose.
 */
@Composable
internal fun OptionalPermissionCard(card: OptionalPermissionCards.Card, onAllow: () -> Unit, onDontAskAgain: () -> Unit) {
    val accent = LocalCvBrand.current.warning
    val tinted = accent.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface)
    val line = when (card.item) {
        SetupItem.CALL_LOG -> if (card.rulesAffected) R.string.optional_card_call_log_rules else R.string.optional_card_call_log
        SetupItem.CONTACTS -> if (card.rulesAffected) R.string.optional_card_contacts_skip else R.string.optional_card_contacts
        SetupItem.PHONE -> return // required: the red Phone card tells it, never an amber, dismissible one
    }
    CvCard(color = tinted, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text = stringResource(line), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onDontAskAgain) { Text(stringResource(R.string.optional_card_dont_ask)) }
                TextButton(onClick = onAllow) { Text(stringResource(R.string.optional_card_allow)) }
            }
        }
    }
}
