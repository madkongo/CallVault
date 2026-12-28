/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.baba.callvault.R
import com.baba.callvault.data.transcripts.LibraryRowActions
import com.baba.callvault.data.UserWrites
import com.baba.callvault.data.transcripts.Collections
import com.baba.callvault.data.transcripts.TagRepository
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.MarkRemoval
import com.baba.callvault.system.storage.UnstarGuard
import com.baba.callvault.ui.navigation.HomeSection
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CollectionLines
import kotlinx.coroutines.flow.MutableStateFlow

/** The three tabs inside a collection (D10), tap-only (D11). */
enum class CollectionTab { RECORDINGS, TRANSCRIPTS, SUMMARIES }

/**
 * Everything the Collections section keeps while the user moves around (#690 D26), hoisted into the shell above the section
 * switch like [com.baba.callvault.ui.navigation.LibrarySelection]: which collection is open and on which tab, the pending new
 * name (D5), the Add sheet and the rename / delete dialogs. Saved-instance state only (D1): nothing here is stored on disk.
 */
class CollectionShellState internal constructor(
    openTagState: MutableState<String?>,
    openStarredState: MutableState<Boolean>,
    tabState: MutableState<Int>,
    pendingNameState: MutableState<String?>,
    addForState: MutableState<ArrayList<String>?>,
    nameDialogState: MutableState<String?>,
    deleteForState: MutableState<String?>,
    visitState: MutableState<Int>,
) {
    /** The open tag collection, or null (Starred open: [openStarred]; neither: the grid). */
    var openTag by openTagState
    var openStarred by openStarredState
    private var tabIndex by tabState
    /** The name typed for a new collection that has no calls yet (D5); nothing is written before Add. */
    var pendingName by pendingNameState
    /** The names the Add sheet is open for, or null when it is closed. */
    var addFor by addForState
    /** The name dialog: null closed, "" a new collection, else the collection being renamed. */
    var nameDialog by nameDialogState
    /** The collection whose delete is awaiting its confirmation (D8). */
    var deleteFor by deleteForState

    val isOpen: Boolean get() = openTag != null || openStarred

    /** Bumped by every [leave]: a write that finishes later can tell whether the user is still where it started (round 2 L3). */
    private var visit by visitState
    val visitId: Int get() = visit

    /**
     * After a bulk add made a new collection: open it only while the user is still on the same visit to Collections, on the grid,
     * with no other pick started; and clear no selection from here (a selection made meanwhile is the user's).
     */
    fun openAfterAdd(visitAtAdd: Int, tag: String) {
        if (visit != visitAtAdd || isOpen || pendingName != null) return
        openTag = tag
        openStarred = false
        tab = CollectionTab.RECORDINGS
    }

    var tab: CollectionTab
        get() = CollectionTab.entries.getOrElse(tabIndex) { CollectionTab.RECORDINGS }
        set(value) { tabIndex = value.ordinal }

    /**
     * Opens [tag] (null: Starred), on the Recordings tab, with both selections cleared IN THE CLICK (D11): a selection made on
     * another page or tab never carries in.
     */
    fun open(tag: String?, clearSelections: () -> Unit) {
        clearSelections()
        openTag = tag
        openStarred = tag == null
        tab = CollectionTab.RECORDINGS
    }

    /** A tab tap: the selection is cleared in the same handler (D11). */
    fun selectTab(next: CollectionTab, clearSelections: () -> Unit) {
        if (next == tab) return
        clearSelections()
        tab = next
    }

    /**
     * The ONE way out of a collection and of the pending-name pick (D26): the open collection, both selections and the pending
     * name go; a pending name dropped without an Add is told ("Nothing added, so <name> was not made.", D5).
     */
    fun leave(context: Context, clearSelections: () -> Unit) {
        clearSelections()
        openTag = null
        openStarred = false
        tab = CollectionTab.RECORDINGS
        visit++
        dropPending(context)
    }

    /**
     * The section changed (HomeScreen's effect). Leaving Collections ends the visit every time, so a bulk add still saving never
     * opens its collection behind the user (round 3, L-B); an open collection or a pending pick is left as [leave] does. Another
     * section's change touches nothing, and no selection is cleared unless a collection was open.
     */
    fun sectionChanged(inCollections: Boolean, context: Context, clearSelections: () -> Unit) {
        if (inCollections) return
        if (isOpen || pendingName != null) leave(context, clearSelections) else visit++
    }

    /** The pending-name pick is left without an Add: nothing was written, and that is told (D5). */
    fun dropPending(context: Context) {
        val name = pendingName ?: return
        pendingName = null
        Toast.makeText(context, context.getString(R.string.collection_not_made, name), Toast.LENGTH_LONG).show()
    }
}

/** For tests: a shell state backed by plain states. */
internal fun collectionShellStateForTest() = CollectionShellState(
    mutableStateOf(null), mutableStateOf(false), mutableStateOf(0), mutableStateOf(null),
    mutableStateOf(null), mutableStateOf(null), mutableStateOf(null), mutableStateOf(0),
)

@Composable
fun rememberCollectionShellState(): CollectionShellState {
    val openTag = rememberSaveable { mutableStateOf<String?>(null) }
    val openStarred = rememberSaveable { mutableStateOf(false) }
    val tab = rememberSaveable { mutableStateOf(0) }
    val pending = rememberSaveable { mutableStateOf<String?>(null) }
    val addFor = rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    val nameDialog = rememberSaveable { mutableStateOf<String?>(null) }
    val deleteFor = rememberSaveable { mutableStateOf<String?>(null) }
    val visit = rememberSaveable { mutableStateOf(0) }
    return CollectionShellState(openTag, openStarred, tab, pending, addFor, nameDialog, deleteFor, visit)
}

/**
 * The open mark-removal question (#690 D21). Process-level, not composition state: its subjects are held in the guard's in-flight
 * set until it is answered, so a rotation must not drop the question and leave them held.
 */
object CollectionAsk {
    val current = MutableStateFlow<MarkRemoval.Ask?>(null)
}

/**
 * Which text page a bulk delete over a library selection belongs to (D11): an exhaustive answer, so a selection carrying any other
 * section (a collection's) can never reach the Transcripts path by default. Null deletes nothing.
 */
fun libraryDeletePageOf(section: HomeSection?): LibraryRowActions.Page? = when (section) {
    HomeSection.Summaries -> LibraryRowActions.Page.Summaries
    HomeSection.Transcripts -> LibraryRowActions.Page.Transcripts
    else -> null
}

/** Logs the refusal of [libraryDeletePageOf] (always-on, no names). */
fun logLibraryDeleteRefused(context: Context) = CallEndLog.record(context, SafeLine.of(CollectionLines.LIBRARY_DELETE_REFUSED_SECTION))

/** The collection writes the screens start: every one goes through the FIFO or the guard, never straight to Room (#690). */
object CollectionWrites {

    /**
     * Adds [names] (each with its own copy keys, D3) to the collection typed as [input]. The result is told after the commit;
     * [onAdded] (on the main thread) gets the name as stored, for opening the collection a pending name just made (D5).
     */
    fun add(context: Context, names: Map<String, Set<String>>, input: String, starredLabel: String, onAdded: (String) -> Unit = {}) {
        val app = context.applicationContext
        UserWrites.writeTagMany(app, names, input, Collections.refusedKeys(starredLabel)) { done ->
            val text = addMessage(app, done, input)
            if (text != null) UserWrites.tellText(app, text)
            val added = done.result as? TagRepository.AddResult.Added ?: return@writeTagMany
            android.os.Handler(android.os.Looper.getMainLooper()).post { onAdded(added.tag) }
        }
    }

    /** The toast for a bulk add, from the commit's own counts (D2, D3, D6). */
    internal fun addMessage(context: Context, done: UserWrites.ManyResult, input: String): String? {
        val res = context.resources
        return when (val r = done.result) {
            is TagRepository.AddResult.Added -> listOfNotNull(
                res.getQuantityString(R.plurals.collection_added_toast, r.added, r.added, r.tag),
                r.already.takeIf { it > 0 }?.let { res.getQuantityString(R.plurals.collection_already_toast, it, it, r.tag) },
                done.dropped.takeIf { it > 0 }?.let { res.getQuantityString(R.plurals.collection_dropped_toast, it, it) },
            ).joinToString(" ")
            is TagRepository.AddResult.Failed -> context.getString(R.string.collection_add_failed, input.trim())
            TagRepository.AddResult.Refused -> context.getString(R.string.collection_name_starred)
            TagRepository.AddResult.NotATag -> null
        }
    }

    /** Renames [tag] to [input] in the FIFO (a merge on collision, D7), telling the result (D25). No guard: no mark is removed. */
    fun rename(context: Context, tag: String, input: String, starredLabel: String, onRenamed: (String) -> Unit = {}) {
        val app = context.applicationContext
        UserWrites.write(app, UserWrites.Kind.TAGS, null) {
            when (val r = TagRepository.rename(app, tag, input, Collections.refusedKeys(starredLabel))) {
                is TagRepository.RenameResult.Renamed -> {
                    UserWrites.tellText(app, app.getString(R.string.collection_renamed_toast, r.name))
                    android.os.Handler(android.os.Looper.getMainLooper()).post { onRenamed(r.name) }
                }
                is TagRepository.RenameResult.Failed -> {
                    CallEndLog.record(app, SafeLine.of(CollectionLines.COLLECTION_EDIT_FAILED, Arg.code(TagRepository.EditOp.RENAME), Arg.cls(r.error)))
                    UserWrites.tellText(app, app.getString(R.string.collection_rename_failed, tag))
                }
                TagRepository.RenameResult.Refused -> UserWrites.tellText(app, app.getString(R.string.collection_name_starred))
                TagRepository.RenameResult.NotATag, TagRepository.RenameResult.Unchanged -> Unit
            }
        }
    }

    /** Shows the guard's outcome: BUSY is told, an ask is raised, a started removal tells its own result. */
    fun onOutcome(context: Context, outcome: MarkRemoval.Outcome) {
        when (outcome) {
            MarkRemoval.Outcome.Busy -> UserWrites.tellText(context, context.getString(R.string.marks_busy))
            MarkRemoval.Outcome.Started -> Unit
            is MarkRemoval.Outcome.Asking -> {
                val held = CollectionAsk.current.value
                // One question at a time: a second one is answered "keep", so nothing changes without the user's answer.
                if (held == null) CollectionAsk.current.value = outcome.ask
                else UserWrites.launchDurable(UserWrites.Kind.TAGS) { UnstarGuard.keepMarks(context, outcome.ask) }
            }
        }
    }

    /** "Remove from <name>", "Delete collection" and a chip's remove all start here, off the main thread, through the guard. */
    fun removeFromCollection(context: Context, names: Set<String>, tag: String) = UserWrites.launchDurable(UserWrites.Kind.TAGS) {
        onOutcome(context.applicationContext, UnstarGuard.removeFromCollection(context, names, tag))
    }

    fun removeTag(context: Context, name: String, tag: String) = UserWrites.launchDurable(UserWrites.Kind.TAGS) {
        onOutcome(context.applicationContext, UnstarGuard.removeTag(context, name, tag))
    }

    fun deleteCollection(context: Context, tag: String) = UserWrites.launchDurable(UserWrites.Kind.TAGS) {
        onOutcome(context.applicationContext, UnstarGuard.deleteCollection(context, tag))
    }

    fun answer(context: Context, ask: MarkRemoval.Ask, remove: Boolean) {
        CollectionAsk.current.value = null
        UserWrites.launchDurable(UserWrites.Kind.TAGS) {
            if (remove) UnstarGuard.confirmMarks(context, ask) else UnstarGuard.keepMarks(context, ask)
        }
    }
}

/** How a Transcripts or Summaries page is drawn as a collection's tab (#690 D10). */
class CollectionFrame(
    val title: String,
    val emptyText: String,
    val header: @Composable () -> Unit,
    /** The top-bar arrow: leaves the collection (D26), where the page's own arrow goes to the Hub. */
    val onBack: () -> Unit,
)
