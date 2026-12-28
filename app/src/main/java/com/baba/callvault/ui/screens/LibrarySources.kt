/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.baba.callvault.data.transcripts.LibraryCounts
import com.baba.callvault.data.transcripts.SummariesPage
import com.baba.callvault.data.transcripts.TranscriptsPage
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The UNFILTERED sources the Transcripts and Summaries pages are built from, in ONE helper used by those pages and by a
 * collection's tabs (#690 D10), so the two cannot drift. Each field is null until its source has answered once (D28).
 *
 * Re-read on arrival ([key] is the section) for the reason the hub's counts are: the guard inside LibraryCounts answers "is there a
 * transcripts database?" when it is called, and a flow remembered before the user's first transcript would answer empty for ever.
 */
class LibraryPageSources(
    val entries: List<TranscriptEntry>?,
    /** The open "Transcribe again" runs (G10 §7.2); null until read, which keeps them in working only. */
    val redoNames: Set<String>?,
    val summarised: List<String>?,
    val workInfos: List<WorkInfo>?,
) {
    /** The Transcripts page's groups, before any search. */
    fun transcriptGroups(transcribeOnly: List<String>): TranscriptsPage.Groups? =
        entries?.let { TranscriptsPage.group(it, transcribeOnly, redoNames = redoNames) }

    /** The Summaries page's groups, before any search. */
    fun summaryGroups(): SummariesPage.Groups? =
        if (summarised == null || workInfos == null) null else SummariesPage.group(summarised, SummariesPage.jobsOf(workInfos))
}

private fun <T> Flow<T>.orNullFirst(): Flow<T?> = map { it }

@Composable
fun rememberLibraryPageSources(context: Context, key: Any?): LibraryPageSources {
    val entries by remember(key) { LibraryCounts.transcripts(context).orNullFirst() }.collectAsStateWithLifecycle(initialValue = null)
    val redoNames by produceState<Set<String>?>(null, entries) {
        value = entries?.let { com.baba.callvault.data.transcripts.TranscriptRedo.names(context, it) }
    }
    val summarised by remember(key) { LibraryCounts.summarisedNames(context).orNullFirst() }.collectAsStateWithLifecycle(initialValue = null)
    // The queue, for the whole page at once: rememberSummaryState is per-recording, and asked on a row it would put one WorkManager
    // observer and two database observers behind every visible line of the list.
    val workManager = remember(context) { WorkManager.getInstance(context) }
    val workInfos by remember(workManager) { com.baba.callvault.ui.common.summaryWorkInfos(workManager).orNullFirst() }
        .collectAsStateWithLifecycle(initialValue = null)
    return LibraryPageSources(entries, redoNames, summarised, workInfos)
}

/**
 * What the Collections page, its tabs and the Hub's count read (#690), each source null until it has answered once (D28).
 * Composed only on the Hub and in the Collections section, so no other page pays for the observers.
 */
@Composable
fun rememberCollectionSources(
    context: Context,
    key: Any?,
    recordings: List<com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem>?,
    transcribeOnly: List<String>,
): CollectionSources {
    val pages = rememberLibraryPageSources(context, key)
    val assignments by remember(key) { com.baba.callvault.data.transcripts.TagRepository.assignments(context).orNullFirst() }
        .collectAsStateWithLifecycle(initialValue = null)
    val stars by remember(key) { com.baba.callvault.data.transcripts.FavouriteRepository.all(context).map<List<String>, Set<String>?> { it.toSet() } }
        .collectAsStateWithLifecycle(initialValue = null)
    return CollectionSources(assignments, stars, recordings, pages.transcriptGroups(transcribeOnly), pages.summaryGroups())
}
