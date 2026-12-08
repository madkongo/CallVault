/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.services.recording.aftercall.AfterCallDecision
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.services.recording.aftercall.AfterCallText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import android.os.SystemClock
import androidx.compose.runtime.saveable.Saver
import com.baba.callvault.ProcessScope
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.withContext

/**
 * The calls waiting for a keep-or-delete answer, in one list shown when the app opens (GitHub #94, opt-in "Also ask when I open
 * CallVault"). One list rather than one modal per call: a day of swiped questions would otherwise be ten dialogs.
 *
 * Rows are the held calls without a Delete committed, oldest first, re-read whenever the store changes. A Delete tap changes nothing
 * in the store: the row reads "Deleted, Undo" and its question notification stays ([WaitingListModel]). The delete is committed after
 * the 10 s Undo window or when the list closes, whichever comes first. Every Delete re-checks the keyguard (C77). The list ignores
 * taps for its first 600 ms (it opens by itself, under the finger that opened the app). It closes itself when nothing is undecided
 * and no Undo is pending. The marks survive a rotation.
 */
@Composable
internal fun AfterCallWaitingDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    var rows by remember { mutableStateOf<List<Row>>(emptyList()) }
    var model by rememberSaveable(stateSaver = ModelSaver) { mutableStateOf(WaitingListModel()) }
    var confirmDeleteAll by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var loaded by remember { mutableStateOf(false) }
    val committing = remember { mutableStateOf(emptySet<String>()) }
    val openedAt = rememberSaveable { SystemClock.elapsedRealtime() }
    fun guardOpen() = WaitingListModel.acceptsTap(openedAt, SystemClock.elapsedRealtime())
    // Security review 2.5.2, L4: Delete, Delete all and Keep all are refused when another app's window covered the list during the tap.
    val obscured = remember { ObscuredTouch.Tracker() }
    fun refusedObscured(answer: ObscuredTouch.Answer): Boolean =
        obscured.lastGestureObscured.also { if (it) ObscuredTouch.refuse(context, answer) }

    /** Commits the marks of [names] (the real delete), once each; the row leaves when the store says so. */
    fun commit(names: Collection<String>) {
        val fresh = names.filter { it !in committing.value }
        if (fresh.isEmpty()) return
        committing.value = committing.value + fresh
        ProcessScope.scope.launch { commitDeletes(context, fresh) }
    }

    // The listener is held in a remembered field: SharedPreferences keeps listeners weakly.
    val listener = remember { SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> version++ } }
    DisposableEffect(Unit) {
        AfterCallDecisions.registerListener(context, listener)
        AfterCallWaitingState.isOpen = true
        onDispose {
            AfterCallDecisions.unregisterListener(context, listener)
            AfterCallWaitingState.isOpen = false
        }
    }
    LaunchedEffect(version) {
        rows = withContext(Dispatchers.IO) { readRows(context) }
        loaded = true
        model = model.onlyIn(rows.mapTo(HashSet()) { it.name })
        committing.value = committing.value.filterTo(HashSet()) { n -> rows.any { it.name == n } }
    }
    // The Undo window: a mark is committed when its ten seconds are up.
    LaunchedEffect(model.pending) {
        while (true) {
            val open = WaitingListModel(model.pending.filterKeys { it !in committing.value })
            val wait = open.nextDueInMs(SystemClock.elapsedRealtime()) ?: break
            delay(wait)
            val due = open.due(SystemClock.elapsedRealtime())
            if (due.isNotEmpty()) commit(due)
        }
    }
    // Closes when nothing is undecided and no Undo is pending; the last row's own Undo keeps it open until the delete is committed.
    LaunchedEffect(rows, loaded, model) {
        val undecided = rows.count { it.name !in model.pending }
        if (WaitingListModel.shouldClose(loaded, undecided, model.pending.size)) onClose()
    }

    /** Leaves the list: pending Deletes are committed first (the user chose them), then what is still waiting is asked in the shade. */
    fun leave() {
        val marked = model.pending.keys.toList()
        committing.value = committing.value + marked
        ProcessScope.scope.launch {
            commitDeletes(context, marked)
            runIoLogged { AfterCallDecision.askByNotification(context) }
        }
        onClose()
    }

    AlertDialog(
        onDismissRequest = { leave() },
        title = { Text(pluralStringResource(R.plurals.after_call_waiting_title, rows.size, rows.size)) },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(rows, key = { it.name }) { row ->
                    WaitingRow(
                        row = row,
                        isDeleted = row.name in model.pending,
                        canUndo = row.name !in committing.value,
                        onKeep = {
                            if (guardOpen() && !refusedObscured(ObscuredTouch.Answer.LIST_KEEP)) runIo { AfterCallDecision.keepAndTell(context, row.name) }
                        },
                        deleteModifier = Modifier.trackObscured(obscured),
                        keepModifier = Modifier.trackObscured(obscured),
                        onDelete = {
                            if (!guardOpen() || isLocked(context) || refusedObscured(ObscuredTouch.Answer.LIST_DELETE)) return@WaitingRow
                            model = model.delete(row.name, SystemClock.elapsedRealtime())
                        },
                        onUndo = { model = model.undo(row.name) },
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (model.batch.any { it in model.pending && it !in committing.value }) {
                    TextButton(onClick = { model = model.undoAll() }) { Text(stringResource(R.string.after_call_waiting_undo_all)) }
                } else {
                    TextButton(modifier = Modifier.trackObscured(obscured), onClick = {
                        if (!guardOpen() || refusedObscured(ObscuredTouch.Answer.LIST_KEEP_ALL)) return@TextButton
                        val names = rows.filter { it.name !in model.pending }.map { it.name }
                        runIo { names.forEach { AfterCallDecision.keepAndTell(context, it) } }
                    }) { Text(stringResource(R.string.after_call_waiting_keep_all)) }
                    TextButton(modifier = Modifier.trackObscured(obscured), onClick = {
                        if (!guardOpen() || isLocked(context) || refusedObscured(ObscuredTouch.Answer.LIST_DELETE_ALL)) return@TextButton
                        confirmDeleteAll = ArrayList(rows.filter { it.name !in model.pending }.map { it.name })
                    }) { Text(stringResource(R.string.after_call_waiting_delete_all), color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { leave() }) { Text(stringResource(R.string.after_call_waiting_later)) }
        },
    )

    confirmDeleteAll?.let { names ->
        AlertDialog(
            onDismissRequest = { confirmDeleteAll = null },
            title = { Text(pluralStringResource(R.plurals.after_call_waiting_delete_all_title, names.size, names.size)) },
            text = { Text(stringResource(R.string.after_call_waiting_delete_all_message)) },
            confirmButton = {
                TextButton(modifier = Modifier.trackObscured(obscured), onClick = {
                    if (refusedObscured(ObscuredTouch.Answer.LIST_DELETE_ALL)) return@TextButton
                    confirmDeleteAll = null
                    if (isLocked(context)) return@TextButton
                    model = model.deleteAll(names, SystemClock.elapsedRealtime())
                }) { Text(stringResource(R.string.after_call_delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteAll = null }) { Text(stringResource(R.string.general_cancel)) } },
        )
    }
}

private val ModelSaver = Saver<WaitingListModel, ArrayList<String>>(save = { it.encode() }, restore = { WaitingListModel.decode(it) })

@Composable
private fun WaitingRow(
    row: Row,
    isDeleted: Boolean,
    canUndo: Boolean,
    onKeep: () -> Unit,
    onDelete: () -> Unit,
    onUndo: () -> Unit,
    deleteModifier: Modifier = Modifier,
    keepModifier: Modifier = Modifier,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(row.title, style = MaterialTheme.typography.bodyLarge)
        row.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (isDeleted) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.after_call_waiting_deleted_row), Modifier.padding(end = 8.dp))
                if (canUndo) TextButton(onClick = onUndo) { Text(stringResource(R.string.after_call_undo)) }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDelete, modifier = deleteModifier) { Text(stringResource(R.string.after_call_delete), color = MaterialTheme.colorScheme.error) }
                Button(onClick = onKeep, modifier = keepModifier) { Text(stringResource(R.string.after_call_keep)) }
            }
        }
    }
}

/** One waiting call as the list shows it. */
internal data class Row(val name: String, val title: String, val detail: String?)

/** Reads the waiting calls off the main thread: who and how long (a header read), and the outcome and backup lines. A call with a committed Delete is not waiting. */
internal fun readRows(context: Context): List<Row> =
    AfterCallDecisions.all(context).filterNot { it.deleteRequested }.sortedBy { it.askedAt }.map { held ->
        Row(held.displayName, AfterCallText.popupSubtitle(context, held.displayName, AfterCallText.durationOf(context, held)), AfterCallText.detailLines(context, held))
    }

/**
 * Commits the Deletes the user chose in the list (after their Undo window, or when the list closed): the real delete is scheduled and
 * the question notification goes. Nothing here touches a name that is not in [names].
 */
internal fun commitDeletes(context: Context, names: Collection<String>) {
    names.forEach { name -> runCatching { AfterCallDecision.delete(context, name, notify = false) }.onFailure { logFailure(it) } }
}

private fun isLocked(context: Context): Boolean =
    context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked ?: true

private fun runIo(block: () -> Unit) {
    ProcessScope.scope.launch { runIoLogged(block) }
}

private fun runIoLogged(block: () -> Unit) {
    runCatching(block).onFailure { logFailure(it) }
}

private fun logFailure(t: Throwable) {
    AppLogger.w("CV:AfterCall", "A waiting-list answer failed: ${t.javaClass.simpleName}")
}

/** Process-wide: true only while the list is composed AND MainActivity is resumed (see MainActivity). Read by [AfterCallDecision.askByNotification]'s callers. */
internal object AfterCallWaitingState {
    @Volatile
    @JvmField
    var isOpen: Boolean = false
}
