/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.baba.callvault.R
import com.baba.callvault.data.UserWrites
import com.baba.callvault.ui.common.NoteCounter
import com.baba.callvault.ui.common.NoteSaveStatus
import com.baba.callvault.ui.common.rememberNoteDraft

/** The test tag of the sheet's note field. */
internal const val NOTE_SHEET_FIELD_TAG = "note_sheet_field"

/**
 * The note of one call, edited from the list (#688): the same note as the recording page's Note card, through the same
 * draft and the same writer, so there is still one note per call. Saves as it is typed; Done, back and the scrim only
 * close it, and closing saves what is still pending (the draft's dispose flush). [note] null: not read yet, nothing is
 * shown. Hosted by the screen, not by a list row, so a row's key changing or scrolling away leaves it alone (review L1).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecordingNoteSheet(label: String, recordingKey: String, note: String?, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    // Not read yet (a sheet restored by rotation or process death): no field and no draft, so a key pressed before
    // Room's first read can never be saved over the real note (review M1).
    val stored = note ?: return
    val failedNotes by UserWrites.failedNotes.collectAsStateWithLifecycle()
    val draft = rememberNoteDraft(stored = stored, key = recordingKey, onSave = onSave, saveFailed = recordingKey in failedNotes)
    // Counted like the row's delete dialog, so "Stay paired for good?" does not open over it.
    DisposableEffect(Unit) {
        HomeDialogGate.rowDialogsOpen++
        onDispose { HomeDialogGate.rowDialogsOpen-- }
    }
    val focus = remember { FocusRequester() }
    // The keyboard comes up with the sheet: it was opened to write.
    LaunchedEffect(Unit) {
        try {
            focus.requestFocus()
        } catch (_: IllegalStateException) {
            // The field was not laid out yet; a tap on it works as on the page.
        }
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // Done slides the sheet away first, then closes it (review L2); closing still flushes the draft on dispose.
    var closing by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(closing) {
        if (closing) {
            try {
                sheetState.hide()
            } finally {
                onDismiss()
            }
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.navigationBarsPadding().imePadding().padding(start = 20.dp, end = 20.dp, bottom = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.playback_note_title) + " · " + label,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                NoteSaveStatus(draft)
            }
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = draft.text,
                onValueChange = draft::edit,
                placeholder = { Text(stringResource(R.string.playback_note_hint)) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp).focusRequester(focus).testTag(NOTE_SHEET_FIELD_TAG),
                // Content direction: a note is written in the language the call was in.
                textStyle = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
            )
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                NoteCounter(draft.text, Modifier.weight(1f))
                Spacer(Modifier.width(12.dp))
                TextButton(onClick = { closing = true }) { Text(stringResource(R.string.note_sheet_done)) }
            }
        }
    }
}
