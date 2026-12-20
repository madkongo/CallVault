/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R

/**
 * "Add to…" (#690): the collections to add the picked calls to, and "New collection…" that names one and adds at once (an
 * import, text only, can start a collection this way, D5). Starred is not offered (O5): the star buttons stay the only star door.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddToCollectionSheet(
    /** Null while the tag list loads: a spinner, never "No collections yet" (round 2 L2). */
    collections: List<String>?,
    /** How many recordings the pick adds, for the title. */
    count: Int,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
    onNew: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(pluralStringResource(R.plurals.collection_add_sheet_title_count, count, count), style = MaterialTheme.typography.titleMedium)
            if (collections == null) {
                Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                return@Column
            }
            if (collections.isEmpty()) {
                Text(
                    stringResource(R.string.collection_add_none),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LazyColumn {
                items(collections, key = { it }) { tag -> SheetRow(Icons.Filled.Folder, tag) { onPick(tag) } }
                item { SheetRow(Icons.Filled.Add, stringResource(R.string.collection_add_new), onNew) }
            }
        }
    }
}

@Composable
private fun SheetRow(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}

/** The selection bar's two collection buttons (#690): "Add to…" and, inside a tag collection, "Remove from <name>". */
@Composable
fun CollectionSelectionActions(onAddTo: (() -> Unit)?, onRemoveFrom: (() -> Unit)?, removeLabel: String?, enabled: Boolean) {
    onAddTo?.let {
        IconButton(onClick = it, enabled = enabled) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.PlaylistAdd,
                contentDescription = stringResource(R.string.collection_add_sheet_title),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    onRemoveFrom?.let {
        IconButton(onClick = it, enabled = enabled) {
            Icon(
                imageVector = Icons.Filled.RemoveCircleOutline,
                contentDescription = removeLabel,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
