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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.data.transcripts.Collections
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.common.CvScaffold

/**
 * The Collections page (#690): Starred first, then every collection the pages show a call of (D4), and a "New collection" card.
 * [cards] null means a source has not answered yet: a loading state, never "No calls yet" (D28).
 */
@Composable
fun CollectionsScreen(
    cards: List<Collections.Card>?,
    onBack: () -> Unit,
    onOpen: (String?) -> Unit,
    onNew: () -> Unit,
    onRename: (String) -> Unit,
    onDelete: (String) -> Unit,
    modifier: Modifier = Modifier,
    titleTrailing: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current
    CvScaffold(
        modifier = modifier.fillMaxSize(),
        title = stringResource(R.string.home_collections_title),
        subtitle = stringResource(R.string.collections_keep_note),
        onBack = onBack,
        titleTrailing = titleTrailing,
    ) { innerPadding ->
        if (cards == null) {
            Box(Modifier.fillMaxSize().padding(innerPadding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@CvScaffold
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(COLUMNS),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 20.dp, end = 20.dp,
                top = innerPadding.calculateTopPadding() + 8.dp,
                bottom = innerPadding.calculateBottomPadding() + 28.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    text = stringResource(R.string.collections_long_press_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(cards, key = { it.tag ?: "\u0000starred" }) { card ->
                var menu by remember { mutableStateOf(false) }
                val starredLongPress = stringResource(R.string.collections_starred_long_press)
                Box {
                    FolderCard(
                        icon = if (card.isStarred) Icons.Filled.Star else Icons.Filled.Folder,
                        accent = if (card.isStarred) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary,
                        title = card.tag ?: stringResource(R.string.collections_starred),
                        body = when {
                            card.nameClashesStarred -> stringResource(R.string.collections_card_rename_hint)
                            card.calls == 0 -> stringResource(R.string.collections_no_calls)
                            else -> cardBody(card)
                        },
                        onClick = { onOpen(card.tag) },
                        onLongClick = {
                            if (card.isStarred) {
                                android.widget.Toast.makeText(context, starredLongPress, android.widget.Toast.LENGTH_LONG).show()
                            } else {
                                menu = true
                            }
                        },
                    )
                    val tag = card.tag
                    if (tag != null) {
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            // A name that is Starred's own lists Rename first (D6); it is first for every card anyway.
                            DropdownMenuItem(text = { Text(stringResource(R.string.collection_menu_rename)) }, onClick = { menu = false; onRename(tag) })
                            DropdownMenuItem(text = { Text(stringResource(R.string.collection_menu_delete)) }, onClick = { menu = false; onDelete(tag) })
                        }
                    }
                }
            }
            item(span = { GridItemSpan(1) }) {
                FolderCard(
                    icon = Icons.Filled.Add,
                    accent = MaterialTheme.colorScheme.secondary,
                    title = stringResource(R.string.collections_new),
                    body = "",
                    onClick = onNew,
                )
            }
        }
    }
}

private const val COLUMNS = 2

/** "5 calls · 3 transcripts", as the approved drawing; a part with nothing in it is left out. */
@Composable
private fun cardBody(card: Collections.Card): String {
    val calls = pluralStringResource(R.plurals.collections_card_calls, card.calls, card.calls)
    if (card.transcripts == 0) return calls
    val transcripts = pluralStringResource(R.plurals.collections_card_transcripts, card.transcripts, card.transcripts)
    return stringResource(R.string.collections_card_body, calls, transcripts)
}

@Composable
private fun FolderCard(
    icon: ImageVector,
    accent: Color,
    title: String,
    body: String,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val tinted = accent.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface)
    CvCard(modifier = Modifier.fillMaxWidth(), color = tinted, onClick = onClick, onLongClick = onLongClick, contentPadding = PaddingValues(16.dp)) {
        Box(
            modifier = Modifier.size(40.dp).clip(CircleShape).background(accent.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = accent, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.height(12.dp))
        Text(text = title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
        if (body.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(text = body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
