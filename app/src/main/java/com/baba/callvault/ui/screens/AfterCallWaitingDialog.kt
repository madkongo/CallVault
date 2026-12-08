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
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy
import com.baba.callvault.services.recording.aftercall.AfterCallText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The calls waiting for a keep-or-delete answer, in one list shown when the app opens (GitHub #94, opt-in "Also ask when I open
 * CallVault"). One list rather than one modal per call: a day of swiped questions would otherwise be ten dialogs.
 *
 * Rows are the held calls without a Delete tapped, oldest first, re-read whenever the store changes, so an answer given elsewhere
 * removes its row and the list closes when it is empty. Every Delete re-checks the keyguard (C77). Keep all and Delete all act on the
 * names shown when the button was tapped, so a call that ended while the list was open is never included. A deleted row stays for the
 * Undo window; Delete all offers one Undo all, which re-asks nothing.
 */
@Composable
internal fun AfterCallWaitingDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    var rows by remember { mutableStateOf<List<Row>>(emptyList()) }
    var deleted by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmDeleteAll by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var undoAll by remember { mutableStateOf<List<String>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }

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
    }
    // Closes when nothing waits any more, but not while a deleted row or Undo all is still showing.
    LaunchedEffect(rows, loaded, deleted, undoAll) {
        if (loaded && rows.isEmpty() && deleted.isEmpty() && undoAll.isEmpty()) onClose()
    }

    AlertDialog(
        onDismissRequest = {
            // Later: the waiting questions move to the shade, as when the call-end pop-up is closed.
            withLater(context)
            onClose()
        },
        title = { Text(pluralStringResource(R.plurals.after_call_waiting_title, rows.size, rows.size)) },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(rows, key = { it.name }) { row ->
                    WaitingRow(
                        row = row,
                        isDeleted = row.name in deleted,
                        onKeep = { runIo { AfterCallDecision.keep(context, row.name) } },
                        onDelete = {
                            if (isLocked(context)) return@WaitingRow
                            deleted = deleted + row.name
                            runIo { AfterCallDecision.delete(context, row.name, notify = false) }
                        },
                        onUndo = {
                            deleted = deleted - row.name
                            runIo { AfterCallDecision.undo(context, row.name, repost = false) }
                        },
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (undoAll.isNotEmpty()) {
                    TextButton(onClick = {
                        val names = undoAll
                        undoAll = emptyList()
                        runIo { names.forEach { AfterCallDecision.undo(context, it, repost = false) } }
                    }) { Text(stringResource(R.string.after_call_waiting_undo_all)) }
                } else {
                    TextButton(onClick = {
                        val names = rows.filter { it.name !in deleted }.map { it.name }
                        runIo { names.forEach { AfterCallDecision.keep(context, it) } }
                    }) { Text(stringResource(R.string.after_call_waiting_keep_all)) }
                    TextButton(onClick = {
                        if (!isLocked(context)) confirmDeleteAll = ArrayList(rows.filter { it.name !in deleted }.map { it.name })
                    }) { Text(stringResource(R.string.after_call_waiting_delete_all), color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { withLater(context); onClose() }) { Text(stringResource(R.string.after_call_waiting_later)) }
        },
    )

    confirmDeleteAll?.let { names ->
        AlertDialog(
            onDismissRequest = { confirmDeleteAll = null },
            title = { Text(pluralStringResource(R.plurals.after_call_waiting_delete_all_title, names.size, names.size)) },
            text = { Text(stringResource(R.string.after_call_waiting_delete_all_message)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteAll = null
                    if (isLocked(context)) return@TextButton
                    undoAll = names
                    runIo { names.forEach { AfterCallDecision.delete(context, it, notify = false) } }
                }) { Text(stringResource(R.string.after_call_delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteAll = null }) { Text(stringResource(R.string.general_cancel)) } },
        )
    }
    // The Undo window is the delete work's own delay: after it the rows are gone from the store and the list closes by itself.
    LaunchedEffect(undoAll) {
        if (undoAll.isNotEmpty()) {
            delay(AfterCallPolicy.DELETE_UNDO_WINDOW_MS)
            undoAll = emptyList()
        }
    }
}

@Composable
private fun WaitingRow(row: Row, isDeleted: Boolean, onKeep: () -> Unit, onDelete: () -> Unit, onUndo: () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(row.title, style = MaterialTheme.typography.bodyLarge)
        row.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (isDeleted) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.after_call_waiting_deleted_row), Modifier.padding(end = 8.dp))
                TextButton(onClick = onUndo) { Text(stringResource(R.string.after_call_undo)) }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDelete) { Text(stringResource(R.string.after_call_delete), color = MaterialTheme.colorScheme.error) }
                Button(onClick = onKeep) { Text(stringResource(R.string.after_call_keep)) }
            }
        }
    }
}

/** One waiting call as the list shows it. */
internal data class Row(val name: String, val title: String, val detail: String?)

/** Reads the waiting calls off the main thread: who and how long (a header read), and the outcome and backup lines. */
private fun readRows(context: Context): List<Row> =
    AfterCallDecisions.all(context).filterNot { it.deleteRequested }.sortedBy { it.askedAt }.map { held ->
        Row(held.displayName, AfterCallText.popupSubtitle(context, held.displayName, AfterCallText.durationOf(context, held)), AfterCallText.detailLines(context, held))
    }

private fun isLocked(context: Context): Boolean =
    context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked ?: true

private fun withLater(context: Context) {
    runIo { AfterCallDecision.askByNotification(context) }
}

private fun runIo(block: () -> Unit) {
    Thread { runCatching(block) }.apply { isDaemon = true; name = "cv-after-call" }.start()
}

/** Process-wide: true only while the list is composed AND MainActivity is resumed (see MainActivity). Read by [AfterCallDecision.ask]. */
internal object AfterCallWaitingState {
    @Volatile
    @JvmField
    var isOpen: Boolean = false
}
