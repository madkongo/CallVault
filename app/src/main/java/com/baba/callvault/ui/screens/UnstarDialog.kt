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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.system.storage.UnstarGuard
import com.baba.callvault.system.storage.UnstarRisk
import com.baba.callvault.system.storage.UnstarWording
import java.util.Calendar

/**
 * Asked when removing a star would let the next daily clean-up delete the recording (BabApps #426). "Keep starred" is
 * the default and the way out (also back / tap outside): it changes nothing.
 */
@Composable
fun UnstarDialog(ask: UnstarGuard.Ask, onKeep: () -> Unit, onUnstar: () -> Unit) {
    val context = LocalContext.current
    val time = android.text.format.DateFormat.getTimeFormat(context).format(
        Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, ask.hour); set(Calendar.MINUTE, ask.minute) }.time,
    )
    val body = if (ask.verdict.kind == UnstarRisk.Kind.UNKNOWN) {
        stringResource(R.string.unstar_body_unknown, time)
    } else {
        val parts = UnstarWording.of(ask.verdict)
        // Each constraint is its own string and the joiners are per-locale patterns, so word order stays correct.
        val items = listOfNotNull(
            parts.device.takeIf { it > 0 }?.let { stringResource(R.string.unstar_past_device, it) },
            parts.drive.takeIf { it > 0 }?.let { stringResource(R.string.unstar_past_drive, it) },
            if (parts.cap) stringResource(R.string.unstar_past_cap) else null,
        )
        val past = when (items.size) {
            1 -> items[0]
            2 -> stringResource(R.string.unstar_join_two, items[0], items[1])
            else -> stringResource(R.string.unstar_join_three, items[0], items[1], items[2])
        }
        val from = stringResource(
            when (parts.where) {
                UnstarWording.Where.PHONE -> R.string.unstar_from_phone
                UnstarWording.Where.DRIVE -> R.string.unstar_from_drive
                UnstarWording.Where.BOTH -> R.string.unstar_from_both
            },
        )
        stringResource(R.string.unstar_body_ask, parts.ageDays, past, time, from)
    }
    AlertDialog(
        onDismissRequest = onKeep,
        title = { Text(stringResource(R.string.unstar_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // Which recording, as the list shows it (contact or number, date).
                Text(ask.label, style = MaterialTheme.typography.titleSmall)
                Text(body)
            }
        },
        confirmButton = { TextButton(onClick = onKeep) { Text(stringResource(R.string.unstar_keep)) } },
        dismissButton = { TextButton(onClick = onUnstar) { Text(stringResource(R.string.unstar_confirm)) } },
    )
}
