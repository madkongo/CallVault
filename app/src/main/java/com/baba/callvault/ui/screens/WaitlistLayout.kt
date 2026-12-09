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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.ui.common.SearchLine

/** Everything the layout draws, read once per composition. */
internal data class WaitlistLayoutState(
    val ui: WaitlistUi,
    val all: Int,
    val shown: List<WaitCall>,
    val explain: WaitExplain?,
    val loaded: Boolean,
    /** What Keep acts on, and what Delete acts on (the same rows less engaged ones, unless selected). */
    val keep: BulkTarget,
    val delete: BulkTarget,
    val committing: Set<String>,
    val nowMs: Long,
)

/**
 * The full screen: close, title and "N of M calls shown" (fixed); the one explanation line, search, filter chips, select-all and
 * sort, and the rows, which scroll together (in landscape the controls alone fill the height); and the bottom bar (fixed). A
 * [Surface] over the whole window, so no tap reaches the app below it.
 */
@Composable
internal fun WaitlistLayout(state: WaitlistLayoutState, actions: WaitlistActions) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            WaitlistHeader(state, onClose = { actions.leave(WaitlistClose.CLOSE_BUTTON) })
            WaitlistRowsList(state, actions, Modifier.weight(1f))
            WaitlistBottomBar(state, actions)
        }
    }
}

@Composable
private fun WaitlistHeader(state: WaitlistLayoutState, onClose: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClose) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.general_close)) }
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.waitlist_title), style = MaterialTheme.typography.titleLarge)
            Text(
                pluralStringResource(R.plurals.waitlist_count, state.all, state.shown.size, state.all),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The explanation line, search, filter chips, and select-all and sort: the first item of the scrolling list. */
@Composable
private fun WaitlistControls(state: WaitlistLayoutState, actions: WaitlistActions) {
    state.explain?.let {
        Text(
            WaitlistText.explanation(androidx.compose.ui.platform.LocalContext.current, it),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    SearchLine(
        query = state.ui.view.query,
        onQueryChange = { actions.setView(state.ui.view.copy(query = it)) },
        placeholder = stringResource(R.string.waitlist_search_hint),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
    WaitlistFilters(state.ui.view, onPick = { actions.setView(state.ui.view.copy(filter = it)) })
    WaitlistTools(state, actions)
}

@Composable
private fun WaitlistFilters(view: WaitView, onPick: (WaitFilter) -> Unit) {
    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(WaitFilter.entries) { f ->
            FilterChip(selected = view.filter == f, onClick = { onPick(f) }, label = { Text(stringResource(filterLabel(f))) })
        }
    }
}

private fun filterLabel(f: WaitFilter): Int = when (f) {
    WaitFilter.ALL -> R.string.home_filter_direction_all
    WaitFilter.INCOMING -> R.string.home_filter_direction_incoming
    WaitFilter.OUTGOING -> R.string.home_filter_direction_outgoing
    WaitFilter.NO_CONTACT -> R.string.waitlist_filter_no_contact
}

private fun sortLabel(s: WaitSort): Int = when (s) {
    WaitSort.NEWEST -> R.string.waitlist_sort_newest
    WaitSort.OLDEST -> R.string.waitlist_sort_oldest
    WaitSort.LONGEST -> R.string.waitlist_sort_longest
    WaitSort.SHORTEST -> R.string.waitlist_sort_shortest
}

@Composable
private fun WaitlistTools(state: WaitlistLayoutState, actions: WaitlistActions) {
    val anySelected = WaitlistBulk.hasSelection(state.ui.selected, state.ui.marks.pending.keys)
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { actions.toggleAll(state.shown) }, enabled = anySelected || state.shown.isNotEmpty()) {
            Text(stringResource(if (anySelected) R.string.selection_clear_all else R.string.g09_contact_select_shown))
        }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = { actions.setView(state.ui.view.copy(sort = state.ui.view.sort.next())) }) {
            Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(sortLabel(state.ui.view.sort)))
        }
    }
}

@Composable
private fun WaitlistRowsList(state: WaitlistLayoutState, actions: WaitlistActions, modifier: Modifier) {
    LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(vertical = 4.dp)) {
        item(key = CONTROLS_KEY) { Column { WaitlistControls(state, actions) } }
        if (state.loaded && state.shown.isEmpty()) {
            item(key = NO_MATCH_KEY) {
                Text(
                    stringResource(R.string.waitlist_no_match),
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(state.shown, key = { it.name }) { call ->
            WaitlistRow(
                modifier = Modifier.padding(horizontal = 8.dp),
                call = call,
                selected = call.name in state.ui.selected,
                deleted = call.name in state.ui.marks.pending,
                canUndo = call.name !in state.committing,
                nowMs = state.nowMs,
                onToggle = { actions.toggle(call.name) },
                onUndo = { actions.undo(call.name) },
            )
        }
    }
}

/**
 * Later | Delete | Keep. The labels say what each acts on: "Keep 3" (the selection), "Keep all" (nothing hidden), "Keep 5 shown"
 * (a filter or a search hides the rest). While a "Delete N" batch waits out its Undo, the Delete slot is "Undo all".
 */
@Composable
private fun WaitlistBottomBar(state: WaitlistLayoutState, actions: WaitlistActions) {
    val keep = state.keep
    val delete = state.delete
    val undoAll = state.ui.marks.batch.any { it in state.ui.marks.pending && it !in state.committing }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // Room for "Delete 12 shown" in any language: two lines and slim padding rather than a cut-off label.
        val each = Modifier.weight(1f).heightIn(min = 48.dp)
        OutlinedButton(onClick = { actions.leave(WaitlistClose.LATER) }, modifier = Modifier.weight(0.8f).heightIn(min = 48.dp), contentPadding = SLIM) {
            BarLabel(stringResource(R.string.after_call_waiting_later))
        }
        if (undoAll) {
            OutlinedButton(onClick = { actions.undoAll() }, modifier = each, contentPadding = SLIM) {
                BarLabel(stringResource(R.string.after_call_waiting_undo_all))
            }
        } else {
            OutlinedButton(
                onClick = { actions.delete(delete) },
                enabled = delete.names.isNotEmpty(),
                modifier = each.trackObscured(actions.obscured),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                contentPadding = SLIM,
            ) { BarLabel(deleteLabel(delete)) }
        }
        Button(
            onClick = { actions.keep(keep) },
            enabled = keep.names.isNotEmpty(),
            modifier = each.trackObscured(actions.obscured),
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary),
            contentPadding = SLIM,
        ) { BarLabel(keepLabel(keep)) }
    }
}

private val SLIM = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
private const val CONTROLS_KEY = "controls"
private const val NO_MATCH_KEY = "no-match"

@Composable
private fun BarLabel(text: String) {
    Text(text, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
}

@Composable
private fun keepLabel(t: BulkTarget): String = when (t.scope) {
    BulkScope.SELECTED -> pluralStringResource(R.plurals.waitlist_keep_selected, t.names.size, t.names.size)
    BulkScope.SHOWN -> pluralStringResource(R.plurals.waitlist_keep_shown, t.names.size, t.names.size)
    BulkScope.ALL -> stringResource(R.string.after_call_waiting_keep_all)
}

@Composable
private fun deleteLabel(t: BulkTarget): String = when (t.scope) {
    BulkScope.SELECTED -> pluralStringResource(R.plurals.waitlist_delete_selected, t.names.size, t.names.size)
    BulkScope.SHOWN -> pluralStringResource(R.plurals.waitlist_delete_shown, t.names.size, t.names.size)
    BulkScope.ALL -> stringResource(R.string.after_call_waiting_delete_all)
}

/**
 * "Delete 5 recordings?" (and how many engaged calls are left out and kept, or ticked by hand and deleted too): pinned to the names it
 * was opened for (saved across a rotation), refused when another window covers it.
 */
@Composable
internal fun WaitlistDeleteConfirm(target: BulkTarget, actions: WaitlistActions) {
    AlertDialog(
        onDismissRequest = { actions.cancelConfirm() },
        title = { Text(pluralStringResource(R.plurals.after_call_waiting_delete_all_title, target.names.size, target.names.size)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.after_call_waiting_delete_all_message))
                if (target.spared > 0) Text(pluralStringResource(R.plurals.waitlist_confirm_spared, target.spared, target.spared))
                if (target.engaged > 0) {
                    Text(
                        pluralStringResource(R.plurals.waitlist_confirm_engaged, target.engaged, target.engaged),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(modifier = Modifier.trackObscured(actions.obscured), onClick = { actions.confirmDelete() }) {
                Text(stringResource(R.string.after_call_delete), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { actions.cancelConfirm() }) { Text(stringResource(R.string.general_cancel)) } },
    )
}
