/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.baba.callvault.R

/**
 * One waiting call: a checkbox (the whole row toggles it), the avatar letter ('#' with no contact), the name or number, "Incoming ·
 * date time · m:ss", "Decided in …", and a "Kept: starred" mark on a call the user engaged with (a Delete on the shown rows leaves
 * it out). A row marked Deleted reads "Recording deleted" with its Undo until the delete is committed.
 * Selecting is not an answer, so it needs no tap guard; the answers are the bottom bar's.
 */
@Composable
internal fun WaitlistRow(
    call: WaitCall,
    modifier: Modifier = Modifier,
    selected: Boolean,
    deleted: Boolean,
    canUndo: Boolean,
    nowMs: Long,
    onToggle: () -> Unit,
    onUndo: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val toggle = if (deleted) Modifier else Modifier.toggleable(value = selected, role = Role.Checkbox, onValueChange = { onToggle() })
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(if (selected && !deleted) colors.secondaryContainer else Color.Transparent)
            .then(toggle).padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (deleted) Spacer(Modifier.size(48.dp)) else Checkbox(checked = selected, onCheckedChange = null, modifier = Modifier.size(48.dp))
        Box(Modifier.size(40.dp).clip(CircleShape).background(colors.primaryContainer), contentAlignment = Alignment.Center) {
            Text(WaitlistText.initial(call), color = colors.onPrimaryContainer, style = MaterialTheme.typography.titleMedium)
        }
        Column(Modifier.weight(1f)) {
            Text(WaitlistText.title(context, call), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(WaitlistText.detail(context, call), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            if (deleted) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.after_call_waiting_deleted_row), style = MaterialTheme.typography.bodySmall, color = colors.error)
                    if (canUndo) TextButton(onClick = onUndo, modifier = Modifier.padding(start = 4.dp)) { Text(stringResource(R.string.after_call_undo)) }
                }
            } else {
                Text(
                    WaitlistText.left(context, WaitlistTiming.left(call.decideAtMs, nowMs)),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.outline,
                )
                call.kept?.let { Text(stringResource(WaitlistText.keptLabel(it)), style = MaterialTheme.typography.labelSmall, color = colors.primary) }
            }
        }
    }
}
