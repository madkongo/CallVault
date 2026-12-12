/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashTotals
import com.baba.callvault.data.trash.DeleteDefault
import com.baba.callvault.data.trash.EmptyOutcome
import com.baba.callvault.data.trash.KeptReason
import com.baba.callvault.data.trash.PreferencesTrashSettings
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.trash.RecordingTrash
import com.baba.callvault.data.trash.RestoreOutcome
import com.baba.callvault.data.trash.RestoreResult
import com.baba.callvault.data.trash.TrashEmptyWorker
import com.baba.callvault.data.trash.TrashKey
import com.baba.callvault.data.trash.TrashNotice
import com.baba.callvault.data.trash.TrashSettings
import com.baba.callvault.ui.screens.TrashUi
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.data.trash.key
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * The Trash screen and the Settings trash rows (#539 part C). Every act goes to [RecordingTrash] (part A), which takes the delete
 * lock, journals first and keeps what it cannot prove; this model only asks, shows and tells. One act at a time ([State.busy]):
 * a tap while one runs is ignored, so a double tap cannot restore and then delete the same row.
 *
 * Row states ([State.kept]) come from the last answer this screen was given (an empty's [KeptReason], a restore's
 * FolderUnreachable/Unknown): the entry stores no reason of its own.
 */
class TrashViewModel(
    application: Application,
    private val trash: RecordingTrash,
    private val settings: TrashSettings,
    private val clock: () -> Long,
    private val io: CoroutineDispatcher,
    /** F17 / a shorter keep time: one run of the timed empty now (part A's worker), so "deleted for good now" is what happens. */
    private val onKeepShortened: () -> Unit,
    /** What the low-space step last freed (part A's [TrashNotice.lastFreed]), in bytes; null when there is nothing to tell. */
    private val lastFreedBytes: () -> Long? = { TrashNotice.lastFreed(application)?.bytes },
    /** The freed figure was shown on this screen: part A's [TrashNotice.seen], so it is not shown again. */
    private val freedSeen: () -> Unit = { TrashNotice.seen(application) },
    /** A call's name as the Recordings rows show it (contact, else number, else the file's label); run on [io], one per name. */
    private val labelFor: (String) -> String = { RecordingsRepository.labelFor(application, it) },
) : AndroidViewModel(application) {

    constructor(application: Application) : this(
        application,
        RecordingTrash.get(application),
        PreferencesTrashSettings(application),
        clock = System::currentTimeMillis,
        io = Dispatchers.IO,
        onKeepShortened = { TrashEmptyWorker.runOnce(application) },
    )

    /** F17: [count] items become due if the keep time goes from [from] to [to]. */
    data class KeepConfirm(val from: Int, val to: Int, val count: Int)

    data class State(
        val entries: List<TrashEntry> = emptyList(),
        val totals: TrashTotals = TrashTotals(0, 0),
        val keepDays: Int = TrashSettings.DEFAULT_KEEP_DAYS,
        val deleteDefault: DeleteDefault = DeleteDefault.ASK,
        val kept: Map<TrashKey, KeptReason> = emptyMap(),
        val busy: Boolean = false,
        val notices: List<TrashUi.Notice> = emptyList(),
        val keepConfirm: KeepConfirm? = null,
        /** The first read of the trash has landed (so an empty list means an empty trash). */
        val loaded: Boolean = false,
        /** Reading the trash failed (a Room error): said on the screen instead of an empty list. */
        val loadFailed: Boolean = false,
        /**
         * Bytes the low-space step freed since this screen last showed it (F13, review M3): the only way a user without the
         * notification permission learns why the trash shrank. Stays on the screen for this visit once read.
         */
        val freedBytes: Long? = null,
        /** Titles for entries that store no label (transcript and summary entries), by name; see [TrashUi.titleOf]. */
        val labels: Map<String, String> = emptyMap(),
    )

    private val _state = MutableStateFlow(State(keepDays = settings.keepDays(), deleteDefault = settings.deleteDefault()))
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val freed = try {
                withContext(io) { lastFreedBytes() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Could not read what the low-space clean-up freed: ${e.javaClass.simpleName}")
                null
            }
            if (freed != null && freed > 0L) _state.update { it.copy(freedBytes = freed) }
        }
        viewModelScope.launch {
            trash.observeEntries()
                .catch { e -> readFailed(e) }
                .collect { list ->
                    // A key no longer in the trash has no row to mark.
                    val keys = list.map { it.key() }.toSet()
                    _state.update { s -> s.copy(entries = list, kept = s.kept.filterKeys { it in keys }, loaded = true, loadFailed = false) }
                    resolveLabels(list)
                }
        }
        viewModelScope.launch {
            trash.observeTotals().catch { e -> readFailed(e) }.collect { t -> _state.update { it.copy(totals = t) } }
        }
    }

    /** Names of entries with no stored label, resolved once each off the main thread; a lookup that fails keeps the file's label. */
    private suspend fun resolveLabels(list: List<TrashEntry>) {
        val known = _state.value.labels
        val wanted = list.filter { it.label.isNullOrBlank() }.map { it.displayName }.distinct().filterNot { it in known }
        if (wanted.isEmpty()) return
        val found = try {
            withContext(io) { wanted.associateWith { labelFor(it) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Could not name the trashed texts: ${e.javaClass.simpleName}")
            return
        }
        _state.update { it.copy(labels = it.labels + found) }
    }

    /** A Room error while reading the trash (a damaged or locked database): said on the screen, never a crash (review M2). */
    private fun readFailed(e: Throwable) {
        if (e is CancellationException) throw e
        AppLogger.w(TAG, "Could not read the trash: ${e.javaClass.simpleName}")
        _state.update { it.copy(loaded = true, loadFailed = true) }
    }

    /** Settings may have changed elsewhere (an import, the other screen): re-read both. */
    fun refreshSettings() {
        _state.update { it.copy(keepDays = settings.keepDays(), deleteDefault = settings.deleteDefault()) }
    }

    fun restore(keys: List<TrashKey>) = act { trash.restore(keys).let(::afterRestore) }

    fun deleteForever(keys: List<TrashKey>) {
        val unreachable = unreachableNow()
        act { afterEmpty(trash.deleteForever(keys), unreachable) }
    }

    fun emptyAll() {
        val unreachable = unreachableNow()
        act { afterEmpty(trash.emptyAll(), unreachable) }
    }

    fun noticesShown() = _state.update { it.copy(notices = emptyList()) }

    /** The freed line was on screen: it is marked seen (not shown on the next visit) but stays for this one. */
    fun freedShown() {
        if (_state.value.freedBytes == null) return
        viewModelScope.launch {
            try {
                withContext(io) { freedSeen() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Could not mark the freed figure as seen: ${e.javaClass.simpleName}")
            }
        }
    }

    /** The keep setting row: applies, or asks first when the new time makes items due (F17). */
    fun requestKeepDays(days: Int) {
        if (days !in TrashSettings.KEEP_CHOICES) return
        val from = settings.keepDays()
        if (days == from) return
        viewModelScope.launch {
            val due = try {
                withContext(io) { trash.dueIfKeepDays(days, clock()).size }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Unknown: never apply a change that may delete without the count; tell, change nothing.
                AppLogger.w(TAG, "Could not count what a shorter trash time makes due: ${e.javaClass.simpleName}")
                _state.update { it.copy(notices = listOf(TrashUi.Notice(TrashUi.Note.ACTION_FAILED, 1))) }
                return@launch
            }
            when (val change = TrashUi.keepChange(from, days, due)) {
                TrashUi.KeepChange.Nothing -> Unit
                is TrashUi.KeepChange.Apply -> applyKeep(from, change.days)
                is TrashUi.KeepChange.Confirm -> _state.update { it.copy(keepConfirm = KeepConfirm(change.from, change.to, change.count)) }
            }
        }
    }

    /** F17 confirmed. Applies only while the setting is still what the question was asked from; otherwise nothing. */
    fun confirmKeepDays() {
        val ask = _state.value.keepConfirm ?: return
        _state.update { it.copy(keepConfirm = null) }
        if (settings.keepDays() != ask.from) {
            refreshSettings()
            return
        }
        applyKeep(ask.from, ask.to)
    }

    fun dismissKeepConfirm() = _state.update { it.copy(keepConfirm = null) }

    fun setDeleteDefault(value: DeleteDefault) {
        settings.setDeleteDefault(value)
        refreshSettings()
    }

    private fun applyKeep(from: Int, to: Int) {
        settings.setKeepDays(to)
        refreshSettings()
        // Shorter (never Off: Off empties nothing): the timed empty runs once now. A worker that cannot start is logged; the
        // daily run still comes.
        if (to > TrashSettings.KEEP_OFF && (from <= TrashSettings.KEEP_OFF || to < from)) {
            try {
                onKeepShortened()
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Could not start the trash clean-up after a shorter keep time: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun unreachableNow(): Set<TrashKey> =
        _state.value.kept.filterValues { it == KeptReason.FOLDER_UNREACHABLE }.keys

    private fun afterRestore(outcome: RestoreOutcome) {
        _state.update { s ->
            val kept = s.kept.toMutableMap()
            outcome.results.forEach { (key, r) ->
                when (r) {
                    RestoreResult.FolderUnreachable -> kept[key] = KeptReason.FOLDER_UNREACHABLE
                    RestoreResult.Unknown -> kept[key] = KeptReason.UNKNOWN
                    is RestoreResult.Restored, RestoreResult.NotInTrash -> kept.remove(key)
                    RestoreResult.NameTaken, RestoreResult.NewerText, RestoreResult.FilesGone -> Unit
                }
            }
            s.copy(kept = kept.toMap(), notices = TrashUi.restoreNotices(outcome.results))
        }
    }

    private fun afterEmpty(outcome: EmptyOutcome, unreachable: Set<TrashKey>) {
        _state.update { s ->
            val kept = (s.kept - outcome.emptied.toSet()).toMutableMap()
            outcome.kept.forEach { (key, reason) ->
                if (reason == KeptReason.UNKNOWN || reason == KeptReason.FOLDER_UNREACHABLE) kept[key] = reason else kept.remove(key)
            }
            s.copy(kept = kept.toMap(), notices = TrashUi.emptyNotices(outcome, unreachable))
        }
    }

    /**
     * One act at a time. A throw is told as "stopped partway" (review M7): restore, delete and empty go entry by entry, so earlier
     * entries may already be done; the list, read live, shows what is left. Each entry's own step journals first, so none is lost.
     */
    private fun act(block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                withContext(io) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "A trash act failed: ${e.javaClass.simpleName}")
                _state.update { it.copy(notices = listOf(TrashUi.Notice(TrashUi.Note.ACTION_PARTIAL, 1))) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private companion object {
        const val TAG = "CV:TrashScreen"
    }
}
