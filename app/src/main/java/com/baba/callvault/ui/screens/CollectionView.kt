/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.data.transcripts.LibraryRowActions
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.transcripts.Collections
import com.baba.callvault.data.transcripts.SummariesPage
import com.baba.callvault.data.transcripts.TranscriptRepository
import com.baba.callvault.data.transcripts.TranscriptStatus
import com.baba.callvault.data.transcripts.TranscriptsPage
import com.baba.callvault.ui.common.CvScaffold
import com.baba.callvault.ui.navigation.HomeSection

/** What the Collections section reads; every field null until its source has answered once (D28). */
class CollectionSources(
    val assignments: Map<String, Set<String>>?,
    val stars: Set<String>?,
    /** The unfiltered recordings list, in the main list's default order (D10). */
    val recordings: List<RecordingItem>?,
    val transcripts: TranscriptsPage.Groups?,
    val summaries: SummariesPage.Groups?,
) {
    val loaded: Boolean get() = assignments != null && stars != null && recordings != null && transcripts != null && summaries != null

    /** The rows the three pages would show unfiltered, or null while loading. */
    fun pageSources(): Collections.Sources? {
        if (!loaded) return null
        return Collections.Sources(recordings!!.mapTo(HashSet()) { it.displayName }, transcripts!!.shownNames(), summaries!!.shownNames())
    }

    fun cards(starredLabel: String): List<Collections.Card>? =
        pageSources()?.let { Collections.cards(assignments!!, stars!!, it, starredLabel) }

    /**
     * What an open collection ([tag] null = Starred) shows in its tabs, or null while any source has not answered yet (D28): the tab
     * then draws a spinner, never "This collection is empty now." (round 2 M2: Back from a call re-collects every source from null).
     */
    fun open(tag: String?): OpenCollection? {
        val page = pageSources() ?: return null
        val members = Collections.membersOf(tag, assignments!!, stars!!)
        return OpenCollection(
            card = Collections.counted(members, page, tag),
            recordings = recordings!!.filter { it.displayName in members },
            transcripts = transcripts!!.narrowedTo(members),
            summaries = summaries!!.narrowedTo(members),
        )
    }
}

/** An open collection's rows, every tab from the same loaded sources (D10). */
class OpenCollection(
    val card: Collections.Card,
    val recordings: List<RecordingItem>,
    val transcripts: TranscriptsPage.Groups,
    val summaries: SummariesPage.Groups,
)

/** The recordings-list selection, as the collection's Recordings tab and the new-collection pick use it (D11: the same state). */
class RecordingPick(
    val selected: Set<Uri>,
    val active: Boolean,
    val set: (Set<Uri>, Boolean) -> Unit,
    val onShare: (List<RecordingItem>) -> Unit,
    val onDelete: () -> Unit,
)

/**
 * The Collections section (#690): the grid, a collection with its three tabs, or the pick for a pending new name (D5). Every exit
 * goes through [CollectionShellState.leave] (D26); the Back handler here is enabled only with no selection open, so Back first
 * leaves a selection (the existing handlers), then the collection.
 */
@Composable
fun CollectionsSection(
    state: CollectionShellState,
    sources: CollectionSources,
    pick: RecordingPick,
    librarySelectionActive: Boolean,
    clearSelections: () -> Unit,
    onBackToHub: () -> Unit,
    recordingRow: @Composable (RecordingItem, Map<String, TranscriptStatus>, List<String>) -> Unit,
    librarySelectionFor: @Composable (HomeSection, LibraryRowActions.Page, Set<String>) -> LibrarySelectionUi,
    transcriptsPage: @Composable (TranscriptsPage.Groups, LibrarySelectionUi, CollectionFrame) -> Unit,
    summariesPage: @Composable (SummariesPage.Groups, LibrarySelectionUi, CollectionFrame) -> Unit,
    modifier: Modifier = Modifier,
    titleTrailing: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current
    val starredLabel = stringResource(R.string.collections_starred)
    val anySelection = pick.active || librarySelectionActive
    // The pick for a pending name is selection mode throughout, so its Back leaves it (dropping the name, D5) even while picking.
    BackHandler(enabled = state.pendingName != null || (!anySelection && state.isOpen)) { state.leave(context, clearSelections) }

    val pending = state.pendingName
    if (pending != null) {
        NewCollectionPick(pending, sources.recordings, pick, recordingRow, modifier, onBack = { state.leave(context, clearSelections) }) { picked ->
            val names = picked.associate { it.displayName to HomeUserWrites.copyKeysOf(it) }
            val visit = state.visitId
            state.pendingName = null
            clearSelections()
            CollectionWrites.add(context, names, pending, starredLabel) { stored -> state.openAfterAdd(visit, stored) }
        }
        return
    }
    if (!state.isOpen) {
        CollectionsScreen(
            cards = sources.cards(starredLabel),
            onBack = { state.leave(context, clearSelections); onBackToHub() },
            onOpen = { tag -> state.open(tag, clearSelections) },
            onNew = { state.nameDialog = "" },
            onRename = { state.nameDialog = it },
            onDelete = { state.deleteFor = it },
            modifier = modifier,
            titleTrailing = titleTrailing,
        )
        return
    }
    val tag = state.openTag
    val title = tag ?: starredLabel
    val open = sources.open(tag)
    val header: @Composable () -> Unit = { CollectionTabs(state.tab, open?.card) { state.selectTab(it, clearSelections) } }
    if (open == null) {
        CollectionLoading(title, header, modifier) { state.leave(context, clearSelections) }
        return
    }
    val frame = CollectionFrame(title, stringResource(R.string.collection_empty), header) { state.leave(context, clearSelections) }
    val removeLabel = tag?.let { stringResource(R.string.collection_remove_from, it) }
    val onAddNames: (Collection<String>) -> Unit = { names -> state.addFor = ArrayList(names) }
    when (state.tab) {
        CollectionTab.RECORDINGS -> CollectionRecordingsTab(
            title = title,
            rows = open.recordings,
            pick = pick,
            header = header,
            recordingRow = recordingRow,
            onBack = { state.leave(context, clearSelections) },
            onAdd = { picked -> onAddNames(picked.map { it.displayName }) },
            onRemove = removeFromTab(tag, context, clearSelections),
            removeLabel = removeLabel,
            modifier = modifier,
        )
        CollectionTab.TRANSCRIPTS -> {
            val groups = open.transcripts
            val base = librarySelectionFor(HomeSection.Transcripts, LibraryRowActions.Page.Transcripts, groups.selectableNames())
            transcriptsPage(groups, withCollectionActions(base, tag, removeLabel, onAddNames, context, clearSelections), frame)
        }
        CollectionTab.SUMMARIES -> {
            val groups = open.summaries
            val base = librarySelectionFor(HomeSection.Summaries, LibraryRowActions.Page.Summaries, groups.selectableNames())
            summariesPage(groups, withCollectionActions(base, tag, removeLabel, onAddNames, context, clearSelections), frame)
        }
    }
}

/** A collection whose sources are still loading (D28): its title, the tabs without counts, and a spinner. */
@Composable
private fun CollectionLoading(title: String, header: @Composable () -> Unit, modifier: Modifier, onBack: () -> Unit) {
    CvScaffold(modifier = modifier.fillMaxSize(), title = title, onBack = onBack) { innerPadding ->
        Column(Modifier.fillMaxSize().padding(innerPadding).padding(horizontal = 20.dp)) {
            header()
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        }
    }
}

/** Selection mode inside a collection: Share, Add to…, Remove from <name> (tag collections only), Delete (D11). */
private fun withCollectionActions(
    base: LibrarySelectionUi, tag: String?, removeLabel: String?, onAdd: (Collection<String>) -> Unit,
    context: android.content.Context, clearSelections: () -> Unit,
): LibrarySelectionUi = base.copy(
    onAddTo = { onAdd(base.selected) },
    onRemoveFrom = if (tag == null) null else fun() {
        val picked = base.selected
        clearSelections()
        CollectionWrites.removeFromCollection(context, picked, tag)
    },
    removeFromLabel = removeLabel,
)

/** "Remove from <name>" on the Recordings tab; none in Starred, whose only door is the star (O5). */
private fun removeFromTab(tag: String?, context: android.content.Context, clearSelections: () -> Unit): ((List<RecordingItem>) -> Unit)? =
    if (tag == null) null else fun(picked: List<RecordingItem>) {
        clearSelections()
        CollectionWrites.removeFromCollection(context, picked.mapTo(HashSet()) { it.displayName }, tag)
    }

/** The three tap-only tabs with their counts (D10, D11); counts are blank while a source loads (D28). */
@Composable
private fun CollectionTabs(tab: CollectionTab, card: Collections.Card?, onTab: (CollectionTab) -> Unit) {
    val labels = listOf(
        stringResource(R.string.home_recordings_title) to card?.recordings,
        stringResource(R.string.home_transcripts_title) to card?.transcripts,
        stringResource(R.string.home_summaries_title) to card?.summaries,
    )
    TabRow(selectedTabIndex = tab.ordinal) {
        CollectionTab.entries.forEachIndexed { i, t ->
            val (label, count) = labels[i]
            Tab(
                selected = t == tab,
                onClick = { onTab(t) },
                text = { Text(if (count == null) label else stringResource(R.string.collection_tab_count, label, count)) },
            )
        }
    }
}

/** A collection's Recordings tab: the unfiltered list's rows in the collection, no filters, no search (D10). */
@Composable
private fun CollectionRecordingsTab(
    title: String,
    rows: List<RecordingItem>?,
    pick: RecordingPick,
    header: @Composable () -> Unit,
    recordingRow: @Composable (RecordingItem, Map<String, TranscriptStatus>, List<String>) -> Unit,
    onBack: () -> Unit,
    onAdd: (List<RecordingItem>) -> Unit,
    onRemove: ((List<RecordingItem>) -> Unit)?,
    removeLabel: String?,
    modifier: Modifier,
) {
    val tabRows = rows.orEmpty()
    val tabNames = tabRows.map { it.displayName }
    val tabUris = tabRows.mapTo(HashSet()) { it.uri }
    val picked = tabRows.filter { it.uri in pick.selected }
    CvScaffold(
        modifier = modifier.fillMaxSize(),
        title = if (pick.active) pluralStringResource(R.plurals.home_selected_count, picked.size, picked.size) else title,
        onBack = if (pick.active) ({ pick.set(emptySet(), false) }) else onBack,
        actions = {
            if (pick.active) {
                val has = picked.isNotEmpty()
                IconButton(enabled = has, onClick = { pick.onShare(picked) }) {
                    Icon(Icons.Filled.Share, contentDescription = stringResource(R.string.home_share), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                CollectionSelectionActions(
                    onAddTo = { onAdd(picked) },
                    onRemoveFrom = onRemove?.let { remove -> { remove(picked) } },
                    removeLabel = removeLabel,
                    enabled = has,
                )
                IconButton(enabled = has, onClick = pick.onDelete) {
                    Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.home_delete), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
    ) { innerPadding ->
        RecordingsPickList(innerPadding, rows, tabRows, tabUris, tabNames, pick, header, recordingRow, emptyText = stringResource(R.string.collection_empty))
    }
}

/** D5: after naming a new collection, its calls are picked from the whole (unfiltered) recordings list; Add makes it. */
@Composable
private fun NewCollectionPick(
    name: String,
    recordings: List<RecordingItem>?,
    pick: RecordingPick,
    recordingRow: @Composable (RecordingItem, Map<String, TranscriptStatus>, List<String>) -> Unit,
    modifier: Modifier,
    onBack: () -> Unit,
    onAdd: (List<RecordingItem>) -> Unit,
) {
    val rows = recordings.orEmpty()
    val picked = rows.filter { it.uri in pick.selected }
    // The pick is selection mode from the start: every tap toggles.
    LaunchedEffect(Unit) { if (!pick.active) pick.set(pick.selected, true) }
    CvScaffold(
        modifier = modifier.fillMaxSize(),
        title = stringResource(R.string.collection_pick_title, name),
        onBack = onBack,
        actions = {
            TextButton(enabled = picked.isNotEmpty(), onClick = { onAdd(picked) }) { Text(stringResource(R.string.collection_pick_add)) }
        },
    ) { innerPadding ->
        RecordingsPickList(
            innerPadding, recordings, rows, rows.mapTo(HashSet()) { it.uri }, rows.map { it.displayName }, pick, header = {}, recordingRow,
            emptyText = stringResource(R.string.collections_no_calls),
        )
    }
}

@Composable
private fun RecordingsPickList(
    innerPadding: PaddingValues,
    loading: List<RecordingItem>?,
    rows: List<RecordingItem>,
    uris: Set<Uri>,
    names: List<String>,
    pick: RecordingPick,
    header: @Composable () -> Unit,
    recordingRow: @Composable (RecordingItem, Map<String, TranscriptStatus>, List<String>) -> Unit,
    emptyText: String,
) {
    if (loading == null) {
        Box(Modifier.fillMaxSize().padding(innerPadding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    // Transcript icons for this list's rows only, like the main list's (scoped to the names shown).
    val context = LocalContext.current
    val statuses by remember(names) { TranscriptRepository.statusesFor(context, names) }
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 20.dp, end = 20.dp,
            top = innerPadding.calculateTopPadding() + 8.dp,
            bottom = innerPadding.calculateBottomPadding() + 28.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item { header() }
        if (pick.active && rows.isNotEmpty()) {
            item {
                // Select all picks this list's rows only (D11).
                val all = pick.selected.containsAll(uris)
                LibrarySelectAllRow(
                    allSelected = all,
                    someSelected = pick.selected.isNotEmpty() && !all,
                    selectedCount = pick.selected.count { it in uris },
                    onClick = { pick.set(if (all) emptySet() else uris, true) },
                )
            }
        }
        if (rows.isEmpty()) {
            item { LibrarySectionEmpty(title = emptyText, hint = "") }
            return@LazyColumn
        }
        items(rows, key = { it.uri.toString() }) { item -> recordingRow(item, statuses, names) }
    }
}
