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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.baba.callvault.R
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.transcripts.Collections
import com.baba.callvault.system.storage.MarkRemoval
import com.baba.callvault.system.storage.UnstarWhen
import com.baba.callvault.ui.common.BidiText
import java.util.Date

/**
 * The name dialog (#690): [renaming] null names a new collection (D5: the calls are picked next, nothing is made before Add),
 * otherwise renames that one (a merge onto an existing name, D7). The Starred name is refused while typing (D6).
 */
@Composable
fun CollectionNameDialog(
    renaming: String?,
    existing: Collection<String>,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(renaming.orEmpty()) }
    val starredLabel = stringResource(R.string.collections_starred)
    val verdict = Collections.verdict(text, existing, renaming, starredLabel)
    val shown = com.baba.callvault.data.transcripts.TagName.canonical(text, existing.filterNot { it == renaming }).orEmpty()
    val message = when (verdict) {
        Collections.NameVerdict.STARRED -> stringResource(R.string.collection_name_starred)
        Collections.NameVerdict.MERGES -> stringResource(R.string.collection_name_merges, shown)
        else -> null
    }
    val canConfirm = verdict == Collections.NameVerdict.OK || verdict == Collections.NameVerdict.MERGES
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (renaming == null) R.string.collection_new_title else R.string.collection_rename_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.collection_name_hint)) },
                )
                message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = canConfirm, onClick = { onConfirm(text) }) {
                Text(stringResource(if (renaming == null) R.string.collection_name_next else R.string.collection_rename_ok))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.collection_cancel)) } },
    )
}

/** D8: deleting a collection never touches a recording; the guard (D21) runs after this confirmation. */
@Composable
fun CollectionDeleteDialog(tag: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.collection_delete_title, tag)) },
        text = { Text(stringResource(R.string.collection_delete_body)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.collection_delete_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.collection_cancel)) } },
    )
}

/**
 * The counted ask before a mark removal could let the clean-up delete calls (D21). All or nothing: "Keep them" and a dismiss
 * change nothing; an UNKNOWN verdict is asked with its own wording.
 */
@Composable
fun MarksAskDialog(ask: MarkRemoval.Ask, onKeep: () -> Unit, onRemove: () -> Unit) {
    val context = LocalContext.current
    val next = UnstarWhen.of(ask.nextSweepAtMillis, ask.hour, ask.minute, System.currentTimeMillis())
    val clock = BidiText.isolate(android.text.format.DateFormat.getTimeFormat(context).format(Date(next.atMillis)))
    val time = stringResource(
        when (next.day) {
            UnstarWhen.Day.TODAY -> R.string.unstar_when_today
            UnstarWhen.Day.TOMORROW -> R.string.unstar_when_tomorrow
        },
        clock,
    )
    val title = when (ask.act) {
        MarkRemoval.Act.DELETE_COLLECTION -> stringResource(R.string.marks_delete_ask_title, ask.tag)
        MarkRemoval.Act.REMOVE_TAG, MarkRemoval.Act.REMOVE_FROM_COLLECTION -> stringResource(R.string.marks_remove_ask_title, ask.tag)
    }
    val body = if (ask.unknownOnly) pluralStringResource(R.plurals.marks_ask_body_unknown, ask.count, ask.count, time)
    else pluralStringResource(R.plurals.marks_ask_body, ask.count, ask.count, time)
    AlertDialog(
        onDismissRequest = onKeep,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = { TextButton(onClick = onKeep) { Text(stringResource(R.string.marks_ask_keep)) } },
        dismissButton = { TextButton(onClick = onRemove) { Text(stringResource(R.string.marks_ask_remove)) } },
    )
}

/**
 * The collection dialogs, drawn by the shell above the section switch (D26) so the Add sheet, the name and delete dialogs and the
 * guard's ask work from every page: Recordings, Transcripts, Summaries, a card's menu and the Collections page.
 * [startPick] opens the pending-name pick (selection mode on the recordings list) after a new collection is named with no calls (D5).
 */
@Composable
fun CollectionShellDialogs(
    state: CollectionShellState,
    /** Every tag name, or null while it loads. */
    allTags: List<String>?,
    libraryRecordings: List<RecordingItem>,
    clearSelections: () -> Unit,
    startPick: () -> Unit,
) {
    val context = LocalContext.current
    val starredLabel = stringResource(R.string.collections_starred)
    val keysOf: (Collection<String>) -> Map<String, Set<String>> = { names ->
        names.associateWith { n -> HomeUserWrites.copyKeysOf(libraryRecordings.firstOrNull { it.displayName == n }) }
    }
    val adding = state.addFor
    if (adding != null && state.nameDialog == null) {
        AddToCollectionSheet(
            collections = allTags?.let { Collections.sheetTags(it, starredLabel) },
            count = adding.size,
            onDismiss = { state.addFor = null },
            onPick = { tag ->
                state.addFor = null
                clearSelections()
                CollectionWrites.add(context, keysOf(adding), tag, starredLabel)
            },
            onNew = { state.nameDialog = "" },
        )
    }
    state.nameDialog?.let { renaming ->
        CollectionNameDialog(
            renaming = renaming.ifEmpty { null },
            existing = allTags.orEmpty(),
            onDismiss = { state.nameDialog = null },
            onConfirm = { input ->
                state.nameDialog = null
                val names = state.addFor
                when {
                    renaming.isNotEmpty() -> CollectionWrites.rename(context, renaming, input, starredLabel) { stored ->
                        if (state.openTag == renaming) state.openTag = stored
                    }
                    // From Add to…: the picked rows go in at once, so an import can start a collection (D5).
                    names != null -> {
                        state.addFor = null
                        clearSelections()
                        CollectionWrites.add(context, keysOf(names), input, starredLabel)
                    }
                    // From "+ New collection": name first, then pick; nothing is made before Add (O1, D5).
                    else -> {
                        clearSelections()
                        state.pendingName = com.baba.callvault.data.transcripts.TagName.canonical(input, allTags.orEmpty()) ?: input.trim()
                        startPick()
                    }
                }
            },
        )
    }
    state.deleteFor?.let { tag ->
        CollectionDeleteDialog(
            tag = tag,
            onDismiss = { state.deleteFor = null },
            onConfirm = {
                state.deleteFor = null
                CollectionWrites.deleteCollection(context, tag)
            },
        )
    }
    val ask by CollectionAsk.current.collectAsStateWithLifecycle()
    ask?.let { open ->
        MarksAskDialog(
            ask = open,
            onKeep = { CollectionWrites.answer(context, open, remove = false) },
            onRemove = { CollectionWrites.answer(context, open, remove = true) },
        )
    }
}
