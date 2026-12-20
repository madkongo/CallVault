/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.CallMerge
import androidx.compose.material.icons.filled.CallSplit
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R

/**
 * The per-row overflow menu: Star, the note (#688), Share, Add to… (#690), then Delete.
 *
 * Delete costs one more tap than it did as a bare icon. That is the right trade for the only
 * destructive action in the list — and it leaves somewhere to put the next row action without
 * squeezing the name further.
 */
@Composable
internal fun RecordingRowMenu(
    onShare: () -> Unit,
    onDelete: () -> Unit,
    /** Null on a row nothing can be merged into it — an import, which was never a call. */
    onMerge: (() -> Unit)? = null,
    onUnMerge: (() -> Unit)? = null,
    onSharePart: () -> Unit = {},
    isFavourite: Boolean = false,
    /** Null leaves Star out of the menu. */
    onToggleFavourite: (() -> Unit)? = null,
    /** Whether the call has a note: the item then reads "Edit note" instead of "Add a note". */
    hasNote: Boolean = false,
    /** Opens the note sheet; null leaves the note out of the menu. */
    onEditNote: (() -> Unit)? = null,
    /** "Add to…" a collection (#690); null leaves it out. */
    onAddToCollection: (() -> Unit)? = null,
) {
    var open by remember { mutableStateOf(false) }

    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.roundOutlined()) {
            Icon(
                imageVector = Icons.Filled.MoreVert,
                contentDescription = stringResource(R.string.home_row_menu),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            // First, as on the card: the same action the star under this menu performs.
            if (onToggleFavourite != null) {
                DropdownMenuItem(
                    text = {
                        Text(stringResource(if (isFavourite) R.string.playback_unstar else R.string.playback_star))
                    },
                    leadingIcon = {
                        Icon(if (isFavourite) Icons.Filled.Star else Icons.Filled.StarBorder, contentDescription = null)
                    },
                    onClick = {
                        open = false
                        onToggleFavourite()
                    }
                )
            }
            if (onEditNote != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(if (hasNote) R.string.note_menu_edit else R.string.transcript_note_add)) },
                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.Notes, contentDescription = null) },
                    onClick = {
                        open = false
                        onEditNote()
                    }
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.home_share)) },
                leadingIcon = { Icon(Icons.Filled.Share, contentDescription = null) },
                onClick = {
                    open = false
                    onShare()
                }
            )
            if (onAddToCollection != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.collection_menu_add)) },
                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = null) },
                    onClick = {
                        open = false
                        onAddToCollection()
                    }
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.share_clip_menu)) },
                leadingIcon = { Icon(Icons.Filled.ContentCut, contentDescription = null) },
                onClick = {
                    open = false
                    onSharePart()
                }
            )
            if (onMerge != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.merge_menu_action)) },
                    leadingIcon = { Icon(Icons.Filled.CallMerge, contentDescription = null) },
                    onClick = {
                        open = false
                        onMerge()
                    }
                )
            }
            if (onUnMerge != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.merge_menu_take_apart)) },
                    leadingIcon = { Icon(Icons.Filled.CallSplit, contentDescription = null) },
                    onClick = {
                        open = false
                        onUnMerge()
                    }
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.home_delete)) },
                leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null) },
                onClick = {
                    open = false
                    onDelete()
                }
            )
        }
    }
}
