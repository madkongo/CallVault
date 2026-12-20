/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.ui.theme.LocalCvBrand

/** The test tag of the strip's text, the part a tap opens the note sheet from. */
internal const val NOTE_STRIP_TEXT_TAG = "note_strip_text"

/** How many lines a note shows on its card before "More". */
internal const val NOTE_STRIP_FOLDED_LINES = 2

/**
 * The note on a recording's card (#688), between the top row and the play row; nothing when [note] is blank.
 *
 * A sky-blue tint with a bar on the start side. Folded to two lines; "More ▾" (only when the note does not fit) unfolds
 * it in place and "Less ▴" folds it again. The fold is a plain remember on purpose: it folds again once the card has
 * scrolled away. A tap on the text calls [onOpen] (the note sheet, or the card's own tap in selection mode); a long
 * press selects, as on the rest of the card.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RecordingNoteStrip(
    note: String,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier,
    /** What a tap does, for a screen reader: "Edit note"; null in selection mode, where a tap selects (review L5). */
    clickLabel: String? = null,
) {
    if (note.isBlank()) return
    var expanded by remember(note) { mutableStateOf(false) }
    var overflows by remember(note) { mutableStateOf(false) }
    val accent = LocalCvBrand.current.info
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(accent.copy(alpha = NOTE_STRIP_TINT_ALPHA))
            .drawBehind {
                val bar = NOTE_STRIP_BAR.toPx()
                val x = if (layoutDirection == LayoutDirection.Rtl) size.width - bar else 0f
                drawRect(accent, topLeft = Offset(x, 0f), size = Size(bar, size.height))
            }
            .padding(start = 12.dp, end = 10.dp, top = 8.dp, bottom = 8.dp)
    ) {
        Text(
            text = note,
            style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = if (expanded) Int.MAX_VALUE else NOTE_STRIP_FOLDED_LINES,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!expanded) overflows = it.hasVisualOverflow },
            modifier = Modifier
                .fillMaxWidth()
                .testTag(NOTE_STRIP_TEXT_TAG)
                .combinedClickable(
                    onClickLabel = clickLabel,
                    role = Role.Button,
                    onClick = onOpen,
                    onLongClick = onLongPress,
                )
        )
        if (expanded || overflows) {
            Text(
                text = stringResource(if (expanded) R.string.general_show_less else R.string.general_show_more) +
                    if (expanded) " ▴" else " ▾",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = accent,
                modifier = Modifier
                    .fillMaxWidth()
                    .wrapContentWidth(Alignment.End)
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .padding(horizontal = 4.dp, vertical = 4.dp)
            )
        }
    }
}

/** The strip's tint: the approved board's `#38BDF824` (0x24 / 255 ≈ 0.14). */
private const val NOTE_STRIP_TINT_ALPHA = 0.14f
private val NOTE_STRIP_BAR = 3.dp
