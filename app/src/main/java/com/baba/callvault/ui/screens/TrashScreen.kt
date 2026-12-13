/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.RestoreFromTrash
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baba.callvault.R
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashTotals
import com.baba.callvault.data.trash.DeleteDefault
import com.baba.callvault.data.trash.TrashKey
import com.baba.callvault.data.trash.TrashSettings
import com.baba.callvault.data.trash.key
import com.baba.callvault.ui.common.CvScaffold
import com.baba.callvault.ui.common.M3DropdownField
import com.baba.callvault.ui.common.OptionItem
import com.baba.callvault.ui.theme.LocalCvBrand
import com.baba.callvault.ui.viewmodels.TrashViewModel

/** Opens the Trash screen from anywhere under the router (Settings ▸ Cleaning up). Null where no router provides it. */
val LocalOpenTrash = staticCompositionLocalOf<(() -> Unit)?> { null }

/**
 * The Trash screen (#539 part C, design §1.3 step 3): rows grouped by "Deleted for good in N days", Restore and ⋮ → Delete
 * permanently per row, long-press selection (Restore / Delete permanently), top-bar Empty trash with a confirm naming count and
 * size, the empty state "Nothing in the trash.", and the Drive note. Every act goes through [TrashViewModel] to
 * [com.baba.callvault.data.trash.RecordingTrash]; results are told in a snackbar, in words ([TrashUi.Notice]).
 */
@Composable
fun TrashScreen(onBack: () -> Unit) {
    val model: TrashViewModel = viewModel()
    val state by model.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { model.refreshSettings() }

    var selection by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val selected = selection.mapNotNull(::decodeKey).toSet()
    var confirmDelete by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var confirmEmpty by rememberSaveable { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current

    // A selected entry that has left the trash (restored, emptied by the timer) is no longer selected.
    LaunchedEffect(state.entries) {
        val liveKeys = state.entries.map { it.key() }.toSet()
        val kept = selection.filter { code -> decodeKey(code)?.let { it in liveKeys } == true }
        if (kept.size != selection.size) selection = kept
    }

    BackHandler(enabled = selection.isNotEmpty()) { selection = emptyList() }
    BackHandler(enabled = selection.isEmpty()) { onBack() }

    val notices = state.notices
    val noticeText = notices.joinToString("\n") { noticeText(context, it) }
    LaunchedEffect(notices) {
        if (notices.isEmpty()) return@LaunchedEffect
        snackbar.showSnackbar(noticeText, withDismissAction = true, duration = SnackbarDuration.Long)
        model.noticesShown()
    }

    // F13: what the low-space clean-up freed, for users who never saw its notification; seen once it is on screen.
    LaunchedEffect(state.freedBytes) { if (state.freedBytes != null) model.freedShown() }

    val red = LocalCvBrand.current.recording
    Box(Modifier.fillMaxSize()) {
        CvScaffold(
            title = if (selection.isEmpty()) stringResource(R.string.trash_title)
                else pluralStringResource(R.plurals.home_selected_count, selection.size, selection.size),
            onBack = if (selection.isEmpty()) onBack else ({ selection = emptyList() }),
            actions = {
                if (selection.isNotEmpty()) {
                    val restorable = state.entries.filter { it.key() in selected }
                        .all { TrashUi.canRestore(TrashUi.rowState(it, state.kept[it.key()])) }
                    IconButton(enabled = !state.busy && restorable, onClick = {
                        model.restore(selected.toList())
                        selection = emptyList()
                    }) {
                        Icon(Icons.Filled.RestoreFromTrash, contentDescription = stringResource(R.string.trash_row_restore))
                    }
                    IconButton(enabled = !state.busy, onClick = { confirmDelete = selection }) {
                        Icon(Icons.Filled.DeleteForever, contentDescription = stringResource(R.string.trash_row_delete_forever), tint = red)
                    }
                } else {
                    // Disabled, and visibly so (never red), when there is nothing to empty: the disabled colour is stated, not left to M3.
                    TextButton(
                        enabled = TrashUi.canEmpty(state.loaded, state.loadFailed, state.busy, state.entries),
                        onClick = { confirmEmpty = true },
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = red,
                            disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_ALPHA),
                        ),
                    ) { Text(stringResource(R.string.trash_empty_action)) }
                }
            },
        ) { padding ->
            if (!state.loaded) {
                // Nothing said until the first read lands: "Nothing in the trash." flashing over a full trash would be a lie.
                Box(Modifier.fillMaxSize().padding(padding))
            } else if (state.entries.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                    val emptyText = stringResource(if (state.loadFailed) R.string.trash_load_failed else R.string.trash_empty_state)
                    Text(
                        listOfNotNull(emptyText, freedText(context, state.freedBytes)).joinToString("\n"),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 24.dp),
                    )
                }
            } else {
                TrashList(
                    state = state,
                    selected = selected,
                    padding = padding,
                    onToggle = { key ->
                        val code = encodeKey(key)
                        selection = if (code in selection) selection - code else selection + code
                    },
                    onRestore = { model.restore(listOf(it)) },
                    onDelete = { confirmDelete = listOf(encodeKey(it)) },
                )
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
    }

    confirmDelete?.let { codes ->
        val keys = codes.mapNotNull(::decodeKey)
        DangerConfirm(
            title = pluralStringResource(R.plurals.trash_delete_forever_confirm_title, keys.size, keys.size),
            message = forgetMessage(
                keys.map { it.kind }.toSet(), keys.size,
                R.plurals.trash_delete_forever_confirm_message, R.plurals.trash_delete_forever_confirm_message_plain,
            ),
            confirm = stringResource(R.string.trash_row_delete_forever),
            onConfirm = {
                confirmDelete = null
                selection = emptyList()
                model.deleteForever(keys)
            },
            onDismiss = { confirmDelete = null },
        )
    }
    if (confirmEmpty) {
        DangerConfirm(
            title = stringResource(R.string.trash_empty_confirm_title),
            message = pluralStringResource(
                if (TrashUi.forgetWords(state.entries.map { it.kind }.toSet()) == TrashUi.ForgetWords.WITH_TEXTS) {
                    R.plurals.trash_empty_confirm_message
                } else {
                    R.plurals.trash_empty_confirm_message_plain
                },
                state.totals.count, state.totals.count,
                Formatter.formatShortFileSize(context, state.totals.bytes),
            ),
            confirm = stringResource(R.string.trash_empty_action),
            onConfirm = {
                confirmEmpty = false
                model.emptyAll()
            },
            onDismiss = { confirmEmpty = false },
        )
    }
}

@Composable
private fun TrashList(
    state: TrashViewModel.State,
    selected: Set<TrashKey>,
    padding: PaddingValues,
    onToggle: (TrashKey) -> Unit,
    onRestore: (TrashKey) -> Unit,
    onDelete: (TrashKey) -> Unit,
) {
    val now = remember(state.entries) { System.currentTimeMillis() }
    val groups = TrashUi.groups(state.entries, state.keepDays, now)
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 88.dp),
    ) {
        item(key = "header") { TrashHeader(state) }
        groups.forEach { group ->
            item(key = "group-${group.daysLeft}") {
                Text(
                    text = if (group.daysLeft <= 0) stringResource(R.string.trash_group_due)
                        else pluralStringResource(R.plurals.trash_group_days_left, group.daysLeft, group.daysLeft),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp),
                )
            }
            // One call can have two entries of one kind (trashed, made again, trashed again): each its own row, by its full key.
            items(group.entries, key = { encodeKey(it.key()) }) { entry ->
                val key = entry.key()
                TrashRow(
                    entry = entry,
                    title = TrashUi.titleOf(entry, state.labels),
                    rowState = TrashUi.rowState(entry, state.kept[key]),
                    busy = state.busy,
                    isSelected = key in selected,
                    selectionMode = selected.isNotEmpty(),
                    onToggle = { onToggle(key) },
                    onRestore = { onRestore(key) },
                    onDelete = { onDelete(key) },
                )
            }
        }
    }
}

/** What the trash costs and how long it keeps things; the Drive note when a Drive copy is held. */
@Composable
private fun TrashHeader(state: TrashViewModel.State) {
    val context = LocalContext.current
    val lines = buildList {
        add(
            if (state.keepDays > TrashSettings.KEEP_OFF) pluralStringResource(R.plurals.trash_header_keep, state.keepDays, state.keepDays)
            else stringResource(R.string.trash_header_off),
        )
        add(totalsText(context, state.totals))
        if (state.entries.any { it.driveUri != null }) add(stringResource(R.string.trash_header_drive_note))
        freedText(context, state.freedBytes)?.let(::add)
    }
    Text(
        text = lines.joinToString("\n"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .padding(horizontal = 14.dp, vertical = 4.dp)
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(12.dp))
            .padding(12.dp),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TrashRow(
    entry: TrashEntry,
    title: String,
    rowState: TrashUi.RowState,
    busy: Boolean,
    isSelected: Boolean,
    selectionMode: Boolean,
    onToggle: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val brand = LocalCvBrand.current
    val kindLine = when (entry.kind) {
        TrashKind.TRANSCRIPT -> stringResource(R.string.trash_row_kind_transcript)
        TrashKind.SUMMARY -> stringResource(R.string.trash_row_kind_summary)
        TrashKind.RECORDING -> null
    }
    val deletedOn = stringResource(
        R.string.trash_row_deleted_on,
        DateUtils.formatDateTime(context, entry.trashedAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH),
    )
    val details = listOfNotNull(
        kindLine,
        deletedOn,
        TrashUi.durationText(entry.durationMs),
        entry.bytes.takeIf { it > 0 }?.let { Formatter.formatShortFileSize(context, it) },
    ).joinToString(" · ")
    val stateLine = when (rowState) {
        TrashUi.RowState.WAITING_FOR_DRIVE -> stringResource(R.string.trash_row_waiting_drive)
        TrashUi.RowState.FOLDER_UNREACHABLE -> stringResource(R.string.trash_row_folder_unreachable)
        TrashUi.RowState.BUSY -> stringResource(R.string.trash_row_busy)
        TrashUi.RowState.NORMAL -> null
    }
    val selectedWord = stringResource(R.string.trash_row_selected)
    val container = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer
    Row(
        modifier = Modifier
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .fillMaxWidth()
            .background(container, RoundedCornerShape(16.dp))
            .combinedClickable(onClick = { if (selectionMode) onToggle() }, onLongClick = onToggle)
            .semantics {
                selected = isSelected
                if (isSelected) contentDescription = "$title, $selectedWord"
            }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (stateLine != null) Text(stateLine, style = MaterialTheme.typography.bodySmall, color = brand.warning)
        }
        if (!selectionMode) {
            OutlinedButton(
                enabled = !busy && TrashUi.canRestore(rowState),
                onClick = onRestore,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = brand.accent),
            ) { Text(stringResource(R.string.trash_row_restore)) }
            RowMenu(enabled = !busy && TrashUi.canDelete(rowState), danger = brand.recording, onDelete = onDelete)
        }
    }
}

@Composable
private fun RowMenu(enabled: Boolean, danger: Color, onDelete: () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Box {
        IconButton(enabled = enabled, onClick = { open = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.home_row_menu))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.trash_row_delete_forever), color = danger) },
                leadingIcon = { Icon(Icons.Filled.DeleteForever, contentDescription = null, tint = danger) },
                onClick = {
                    open = false
                    onDelete()
                },
            )
        }
    }
}

/** A destructive confirm: the confirm button in the brand's stated red, never the M3 error role. */
@Composable
private fun DangerConfirm(title: String, message: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.DeleteForever, contentDescription = null) },
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = onConfirm, colors = ButtonDefaults.textButtonColors(contentColor = LocalCvBrand.current.recording)) {
                Text(confirm)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.general_cancel)) } },
    )
}

/** Home ⋮ menu row "Trash". */
@Composable
fun TrashMenuItem(onOpen: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(R.string.trash_menu_item)) },
        leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null) },
        onClick = onOpen,
    )
}

/** The trash totals for the Settings row, from the shared [TrashViewModel]. */
@Composable
internal fun rememberTrashTotals(): TrashTotals {
    val model: TrashViewModel = viewModel()
    return model.state.collectAsStateWithLifecycle().value.totals
}

/**
 * Settings → Cleaning up: "Trash · N items · X MB" (opens the screen), "Keep deleted calls in the trash for" (Off/7/14/30/60/90,
 * with the F17 confirm when the new time makes entries due), and "When I delete" (Ask each time / Always move to trash / Always
 * delete permanently).
 */
@Composable
fun TrashSettingsRows(totals: TrashTotals, onOpenTrash: () -> Unit) {
    val model: TrashViewModel = viewModel()
    val state by model.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { model.refreshSettings() }
    val context = LocalContext.current

    NavigationRow(
        icon = Icons.Filled.Delete,
        label = stringResource(R.string.trash_settings_row_label),
        value = if (totals.count == 0) stringResource(R.string.trash_settings_row_empty) else totalsText(context, totals),
        onClick = onOpenTrash,
    )

    val keepOptions = TrashUi.KEEP_OPTIONS.map { days ->
        OptionItem(
            days.toString(),
            if (days == TrashSettings.KEEP_OFF) stringResource(R.string.trash_keep_off)
            else pluralStringResource(R.plurals.trash_keep_days, days, days),
        )
    }
    val keepLabel = stringResource(R.string.trash_keep_label)
    val keepDesc = stringResource(R.string.trash_keep_desc)
    WithInfo(keepLabel, keepDesc) {
        DropdownRow {
            M3DropdownField(
                label = keepLabel,
                selected = keepOptions.firstOrNull { it.key == state.keepDays.toString() } ?: keepOptions.first(),
                options = keepOptions,
                onOptionSelected = { opt -> opt.key.toIntOrNull()?.let(model::requestKeepDays) },
            )
        }
    }
    SettingsExplanation(keepDesc)

    val defaultOptions = listOf(
        DeleteDefault.ASK to R.string.trash_delete_default_ask,
        DeleteDefault.TRASH to R.string.trash_delete_default_trash,
        DeleteDefault.PERMANENT to R.string.trash_delete_default_permanent,
    ).map { (value, res) -> OptionItem(value.key, stringResource(res)) }
    val trashOn = state.keepDays > TrashSettings.KEEP_OFF
    DropdownRow {
        M3DropdownField(
            label = stringResource(R.string.trash_delete_default_label),
            selected = defaultOptions.firstOrNull { it.key == state.deleteDefault.key } ?: defaultOptions.first(),
            options = defaultOptions,
            onOptionSelected = { model.setDeleteDefault(DeleteDefault.fromKey(it.key)) },
            enabled = trashOn,
        )
    }
    if (!trashOn) SettingsLiveStatus(stringResource(R.string.trash_delete_default_off_note))

    state.keepConfirm?.let { ask ->
        AlertDialog(
            onDismissRequest = model::dismissKeepConfirm,
            title = { Text(stringResource(R.string.trash_keep_shorten_title)) },
            text = { Text(pluralStringResource(R.plurals.trash_keep_shorten_message, ask.count, ask.count)) },
            confirmButton = {
                TextButton(
                    onClick = model::confirmKeepDays,
                    colors = ButtonDefaults.textButtonColors(contentColor = LocalCvBrand.current.recording),
                ) { Text(pluralStringResource(R.plurals.trash_keep_shorten_confirm, ask.count, ask.count)) }
            },
            dismissButton = { TextButton(onClick = model::dismissKeepConfirm) { Text(stringResource(R.string.general_cancel)) } },
        )
    }
}

/** Part A's "Freed X by emptying old trash" (F13), or null when nothing was freed since the last visit. */
private fun freedText(context: android.content.Context, bytes: Long?): String? =
    bytes?.let { context.getString(R.string.trash_freed_space_notification, Formatter.formatShortFileSize(context, it)) }

private fun totalsText(context: android.content.Context, totals: TrashTotals): String =
    context.resources.getQuantityString(
        R.plurals.trash_totals, totals.count, totals.count, Formatter.formatShortFileSize(context, totals.bytes),
    )

/** One result sentence, with its count where the sentence has one. */
internal fun noticeText(context: android.content.Context, notice: TrashUi.Notice): String {
    val res = context.resources
    return when (notice.note) {
        TrashUi.Note.RESTORED -> res.getQuantityString(R.plurals.trash_restored, notice.count, notice.count)
        TrashUi.Note.DELETED -> res.getQuantityString(R.plurals.trash_deleted_forever, notice.count, notice.count)
        TrashUi.Note.RESTORED_DRIVE_GONE -> context.getString(R.string.trash_restore_drive_gone)
        TrashUi.Note.NAME_TAKEN -> context.getString(R.string.trash_restore_name_taken)
        TrashUi.Note.NEWER_TEXT -> context.getString(R.string.trash_restore_newer_text)
        TrashUi.Note.FOLDER_UNREACHABLE -> context.getString(R.string.trash_restore_folder_unreachable)
        TrashUi.Note.STORAGE_UNKNOWN -> context.getString(R.string.trash_restore_unknown)
        TrashUi.Note.NOT_IN_TRASH -> context.getString(R.string.trash_not_in_trash)
        TrashUi.Note.FILE_STAYS_OLD_FOLDER -> context.getString(R.string.trash_deleted_file_stays_old_folder)
        TrashUi.Note.KEPT_DRIVE_CHANGED -> context.getString(R.string.trash_kept_drive_changed)
        TrashUi.Note.KEPT_UNKNOWN -> context.getString(R.string.trash_kept_unknown)
        TrashUi.Note.KEPT_FOLDER_UNREACHABLE -> context.getString(R.string.trash_kept_folder_unreachable)
        TrashUi.Note.KEPT_BUSY -> context.getString(R.string.trash_kept_busy)
        TrashUi.Note.KEPT_FAILED -> context.getString(R.string.trash_kept_failed)
        TrashUi.Note.KEPT_HELD -> context.getString(R.string.trash_kept_held)
        TrashUi.Note.ACTION_FAILED -> context.getString(R.string.trash_action_failed)
        TrashUi.Note.ACTION_PARTIAL -> context.getString(R.string.trash_action_partial)
        TrashUi.Note.KEPT_FINISHING -> context.getString(R.string.trash_kept_finishing)
        TrashUi.Note.FILES_GONE -> context.getString(R.string.trash_restore_files_gone)
    }
}

/** A selection survives rotation as plain strings: `<kind key>/<trashedAt>/<name>` (neither the kind key nor the number has a slash). */
private fun encodeKey(key: TrashKey): String = "${key.kind.key}/${key.trashedAt}/${key.displayName}"

private fun decodeKey(code: String): TrashKey? {
    val parts = code.split('/', limit = 3)
    if (parts.size != 3) return null
    val kind = TrashKind.entries.firstOrNull { it.key == parts[0] } ?: return null
    val trashedAt = parts[1].toLongOrNull() ?: return null
    return TrashKey(parts[2], kind, trashedAt)
}

/** The delete-forever words: "with its transcript, summary and notes" only when every entry is a recording (review M7). */
@Composable
private fun forgetMessage(kinds: Set<TrashKind>, count: Int, withTexts: Int, plain: Int): String =
    pluralStringResource(if (TrashUi.forgetWords(kinds) == TrashUi.ForgetWords.WITH_TEXTS) withTexts else plain, count)

/** Material's disabled-content alpha, stated here so the disabled "Empty trash" never keeps its red. */
private const val DISABLED_ALPHA = 0.38f
