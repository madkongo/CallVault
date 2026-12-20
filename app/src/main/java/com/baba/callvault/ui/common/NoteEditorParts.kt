/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import com.baba.callvault.R

/** The test tag of [NoteCounter]. */
const val NOTE_COUNTER_TAG = "note_counter"

/** "N / 500" at the end of its line under a note field (#688); in the error colour once the limit is reached, so a refused letter says why. */
@Composable
fun NoteCounter(text: String, modifier: Modifier = Modifier) {
    Text(
        text = "${text.length} / ${NoteLimit.MAX_CHARS}",
        style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Ltr),
        color = noteCounterColor(text.length),
        // Digits stay "12 / 500" in a right-to-left language; the end of the line is the layout's end.
        modifier = modifier.fillMaxWidth().wrapContentWidth(Alignment.End).testTag(NOTE_COUNTER_TAG),
    )
}

/** The counter's colour: the error colour at or past [NoteLimit.MAX_CHARS]. */
@Composable
internal fun noteCounterColor(length: Int) =
    if (length >= NoteLimit.MAX_CHARS) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant

/**
 * "Saved", "Saving…" or "Not saved yet…" beside a note's title: the only sign there is that a field with no Save
 * button keeps what was typed. Nothing while the note is empty and saved.
 */
@Composable
fun NoteSaveStatus(draft: NoteDraft) {
    if (draft.text.isBlank() && draft.isSaved && !draft.retrying) return
    Text(
        text = stringResource(
            when {
                draft.retrying -> R.string.note_not_saved_retrying
                draft.isSaved -> R.string.note_saved
                else -> R.string.note_saving
            }
        ),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** A note field's supporting line: the retry notice while a save waits for a retry, otherwise the counter. */
@Composable
fun NoteSupport(draft: NoteDraft) {
    if (draft.retrying) Text(stringResource(R.string.note_not_saved_retrying)) else NoteCounter(draft.text)
}
