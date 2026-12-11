/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.content.Context
import android.widget.Toast
import com.baba.callvault.ProcessScope
import com.baba.callvault.R
import com.baba.callvault.data.transcripts.LibraryTextDeleter
import com.baba.callvault.data.trash.DeleteChoice
import com.baba.callvault.data.trash.RecordingTrash
import com.baba.callvault.ui.viewmodels.HomeViewModel
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * "Moved to trash · Undo" (#539 part C, design §1.3 step 2) after a trash from Home. One snackbar per batch ("12 calls moved to
 * trash"). Undo restores those names at once ([HomeViewModel.undoTrash], part B). Drawn by the router over Home, because Home's
 * sections each have their own scaffold and none of them owns a snackbar host.
 */
@Composable
fun TrashUndoSnackbar(viewModel: HomeViewModel, modifier: Modifier = Modifier) {
    val host = remember { SnackbarHostState() }
    val snack by viewModel.trashSnack.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val resources = LocalResources.current
    val textOffer by TextTrashUndo.offers.collectAsStateWithLifecycle()
    LaunchedEffect(textOffer) {
        val offer = textOffer ?: return@LaunchedEffect
        val n = offer.result.deleted.size
        val message = if (n == 1) resources.getString(R.string.trash_snack_moved_one)
            else resources.getQuantityString(R.plurals.trash_snack_moved_texts, n, n)
        val result = host.showSnackbar(message, actionLabel = resources.getString(R.string.trash_snack_undo), duration = SnackbarDuration.Long)
        if (result == SnackbarResult.ActionPerformed) TextTrashUndo.undo(context.applicationContext, offer)
        TextTrashUndo.consumed(offer)
    }
    LaunchedEffect(snack) {
        val shown = snack ?: return@LaunchedEffect
        if (shown.names.isEmpty()) {
            viewModel.dismissTrashSnack()
            return@LaunchedEffect
        }
        val message = if (shown.names.size == 1) resources.getString(R.string.trash_snack_moved_one)
            else resources.getQuantityString(R.plurals.trash_snack_moved_many, shown.names.size, shown.names.size)
        val result = host.showSnackbar(
            message = message,
            actionLabel = resources.getString(R.string.trash_snack_undo),
            duration = SnackbarDuration.Long,
        )
        if (result == SnackbarResult.ActionPerformed) viewModel.undoTrash(shown.names)
        viewModel.dismissTrashSnack()
    }
    SnackbarHost(host, modifier.navigationBarsPadding())
}

/**
 * "Moved to trash · Undo" for the text deletes (T1-T4, review M3). A text delete is asynchronous ([LibraryTextDeleter]): the
 * caller registers its batch with [started]; the page's result handler passes the result to [finished], which offers the Undo.
 * Undo restores exactly the entries that batch made ([TrashUi.textUndoKeys]: each name's newest entry of the page's kind since
 * the batch started), never an older trash of the same text.
 */
object TextTrashUndo {
    /** What a batch can be undone with. */
    data class Offer(val result: LibraryTextDeleter.BatchResult, val since: Long)

    /** A trash is stamped after the batch is registered; this slack only guards a clock step between the two. */
    private const val CLOCK_SLACK_MS = 1_000L
    private const val TAG = "CV:TrashUndo"

    private val pending = ConcurrentHashMap<Long, Long>()
    private val _offers = MutableStateFlow<Offer?>(null)
    val offers: StateFlow<Offer?> = _offers.asStateFlow()

    /** Process-level, so leaving the screen cannot stop a restore halfway (like the deleter's own writer): the policy's Process scope. */
    private val scope get() = ProcessScope.scope

    /** Registers batch [seq] when [choice] is a trash; returns [seq]. */
    fun started(choice: DeleteChoice, seq: Long): Long {
        if (choice == DeleteChoice.TRASH && seq > 0) pending[seq] = System.currentTimeMillis() - CLOCK_SLACK_MS
        return seq
    }

    /** True when [result] is a registered text trash (then its Undo is offered when it moved anything). */
    fun finished(result: LibraryTextDeleter.BatchResult): Boolean {
        val since = pending.remove(result.seq) ?: return false
        if (result.deleted.isNotEmpty()) _offers.value = Offer(result, since)
        return true
    }

    fun consumed(offer: Offer) {
        _offers.compareAndSet(offer, null)
    }

    fun undo(context: Context, offer: Offer) {
        scope.launch {
            val problems = try {
                val trash = RecordingTrash.get(context)
                val keys = TrashUi.textUndoKeys(offer.result, trash.observeEntries().first(), offer.since)
                val outcome = trash.restore(keys)
                val notices = TrashUi.restoreNotices(outcome.results).filter { it.note != TrashUi.Note.RESTORED }
                if (keys.size < offer.result.deleted.size) notices + TrashUi.Notice(TrashUi.Note.NOT_IN_TRASH, 1) else notices
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w(TAG, "Undo of a text trash failed: ${e.javaClass.simpleName}")
                listOf(TrashUi.Notice(TrashUi.Note.ACTION_FAILED, 1))
            }
            if (problems.isEmpty()) return@launch
            val text = problems.distinctBy { it.note }.joinToString("\n") { noticeText(context, it) }
            withContext(Dispatchers.Main) { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
        }
    }
}
