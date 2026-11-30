/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import com.baba.callvault.data.calls.CallHistory
import com.baba.callvault.data.calls.PhoneCall
import com.baba.callvault.data.recordings.CallOrigin
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingSource
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.search.NumberSearch
import com.baba.callvault.data.transcripts.RecordingSearch
import com.baba.callvault.ui.viewmodels.HomeViewModel.DirectionFilter
import com.baba.callvault.ui.viewmodels.HomeViewModel.RecordingSort
import com.baba.callvault.ui.viewmodels.HomeViewModel.SourceFilter
import com.baba.callvault.utils.HomeRegion
import com.baba.callvault.utils.PhoneNumberManager
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * What Home's search, filters and sort inputs read, as one value (G11 design note §3.1, N2-126). It holds only what changes the list:
 * the deleting spinner and the status do not, so their updates do not rebuild it.
 */
data class ListingInputs(
    val recordings: List<RecordingItem>,
    val hasLoaded: Boolean,
    /** The catalog is being seeded (G16-B, [com.baba.callvault.data.recordings.CatalogSeed.seeding]): an empty list is "finding", not "none". */
    val seeding: Boolean,
    val tagsByRecording: Map<String, Set<String>>,
    val favourites: Set<String>,
    val contentHits: Map<String, RecordingSearch.ContentHit>,
    val sourceFilter: SourceFilter,
    val directionFilter: DirectionFilter,
    val dateFilter: String?,
    val tagFilter: String?,
    val favouritesOnly: Boolean,
    val sortOrder: RecordingSort,
    /** The [CallOrigin.key] the list is narrowed to, or null for every origin. */
    val appFilter: String?,
    val contactQuery: String,
    val phoneCalls: List<PhoneCall>,
    val callFilter: CallHistory.Filter,
    val callsView: Boolean,
    val region: HomeRegion,
) {
    companion object {
        fun of(state: HomeViewModel.HomeUiState, seeding: Boolean, region: HomeRegion): ListingInputs = ListingInputs(
            recordings = state.recordings,
            hasLoaded = state.hasLoaded,
            seeding = seeding,
            tagsByRecording = state.tagsByRecording,
            favourites = state.favourites,
            contentHits = state.contentHits,
            sourceFilter = state.sourceFilter,
            directionFilter = state.directionFilter,
            dateFilter = state.dateFilter,
            tagFilter = state.tagFilter,
            favouritesOnly = state.favouritesOnly,
            sortOrder = state.sortOrder,
            appFilter = state.appFilter,
            contactQuery = state.contactQuery,
            phoneCalls = state.phoneCalls,
            callFilter = state.callFilter,
            callsView = state.callsView,
            region = region,
        )
    }
}

/** One chip of the app filter: an origin present in the library and how many recordings carry it. [label] is the app's own name, null for the rest. */
data class AppFilterOption(val key: String, val origin: CallOrigin, val label: String?, val count: Int)

/**
 * The per-recording keys a listing build needs, computed once for one `recordings` instance: the day key, the ASCII digits of the
 * number and the [CallOrigin]. Immutable; [RecordingKeysCache] swaps a whole one in, and nothing ever changes a published one.
 */
class RecordingKeys private constructor(val rows: List<Row>) {

    class Row(val item: RecordingItem, val dayKey: String, val digits: String, val origin: CallOrigin)

    companion object {
        suspend fun build(recordings: List<RecordingItem>, onChunk: () -> Unit = {}): RecordingKeys {
            ListingThreadProbe.note()
            val rows = ArrayList<Row>(recordings.size)
            recordings.forEachIndexed { i, item ->
                checkpoint(i, onChunk)
                rows += Row(item, RecordingsRepository.dayKey(item), PhoneNumberManager.asciiDigits(item.number.orEmpty()), CallOrigin.of(item))
            }
            return RecordingKeys(rows)
        }
    }
}

/** The one published [RecordingKeys], for the `recordings` instance it was built from; a build for another instance makes its own and swaps it in. */
class RecordingKeysCache {
    private class Entry(val recordings: List<RecordingItem>, val keys: RecordingKeys)

    @Volatile private var published: Entry? = null

    suspend fun keysFor(recordings: List<RecordingItem>): RecordingKeys {
        published?.takeIf { it.recordings === recordings }?.let { return it.keys }
        val keys = RecordingKeys.build(recordings)
        published = Entry(recordings, keys)
        return keys
    }
}

/** Test probe (G11-B r1 #5): whether a listing build or the day keys ever ran on the main thread. A volatile flag, no cost. */
internal object ListingThreadProbe {
    @Volatile var sawMainThread = false

    fun note() {
        if (android.os.Looper.getMainLooper()?.thread === Thread.currentThread()) sawMainThread = true
    }
}

/** Test probe (G11-B r2): makes the listing build throw for chosen inputs, to prove the view model keeps the previous listing. Null in production. */
internal object ListingFaultProbe {
    @Volatile var failWhen: ((ListingInputs) -> Boolean)? = null

    fun check(inputs: ListingInputs) {
        if (failWhen?.invoke(inputs) == true) throw IllegalStateException("listing fault probe")
    }
}

private const val CHECK_EVERY_ROWS = 256

/** Every [CHECK_EVERY_ROWS] rows: tell the test hook, and stop if a newer build superseded this one (`mapLatest` cancels it). */
private suspend fun checkpoint(index: Int, onChunk: () -> Unit) {
    if (index % CHECK_EVERY_ROWS != 0) return
    onChunk()
    currentCoroutineContext().ensureActive()
}

/**
 * Home's list as one immutable value, derived off the main thread (G11 design note §3.1, N2-126; replaces the uncached getters
 * `HomeUiState` used to run in composition). [build] is a pure function of its inputs and cancels cooperatively.
 */
data class HomeListing(
    val basis: Basis,
    val rows: List<RecordingItem>,
    val reasons: Map<String, RecordingSearch.Why>,
    val emptyState: RecordingsEmptyState,
    val dates: List<String>,
    val tags: List<String>,
    val suggestions: List<String>,
    /** The "All calls" rows; null unless the calls view is on. */
    val callHistory: List<CallHistory.Entry>?,
    val appFilters: List<AppFilterOption>,
    /** The date filter's key when a Loaded, settled listing no longer has that day; null otherwise. The VM clears it. */
    val invalidDateFilter: String?,
    /** The app filter's key when a Loaded, settled listing has no recording of it; null otherwise. The VM clears it. */
    val invalidAppFilter: String?,
) {
    /** [NotLoaded]: the first read has not finished, so nothing here may say "no recordings". */
    enum class Basis { NotLoaded, Loaded }

    companion object {
        /** The value before the first build: shows the loading UI, never an empty card. */
        val LOADING = HomeListing(
            basis = Basis.NotLoaded, rows = emptyList(), reasons = emptyMap(), emptyState = RecordingsEmptyState.NONE,
            dates = emptyList(), tags = emptyList(), suggestions = emptyList(), callHistory = null, appFilters = emptyList(),
            invalidDateFilter = null, invalidAppFilter = null,
        )

        /** How many names the search line offers at once; more is a list to scroll, not a completion. */
        const val MAX_CONTACT_SUGGESTIONS = 8

        /** The single display key used for a recording's contact facet (name, else number, else file). */
        fun contactKey(item: RecordingItem): String = item.contactName ?: item.number ?: item.displayName

        private val assumedTrunkLogged = AtomicBoolean(false)

        /** Tests only: the once-per-process line starts over. */
        internal fun resetForTest() = assumedTrunkLogged.set(false)

        /**
         * @param note receives the one always-on line this build can make (region unknown, so a leading 0 was read as the trunk
         *   prefix), once per process, with no number in it.
         * @param onChunk test hook: called every [CHECK_EVERY_ROWS] rows.
         */
        /**
         * [build], with a safety net (G11-B r1 #4): a throw inside it (ranking, dates, search) logs the failure's class and keeps
         * [previous], so one bad row cannot end the listing's collector and freeze Home for the session. Cancellation passes through.
         */
        suspend fun buildKeeping(previous: HomeListing, note: (SafeLine) -> Unit, build: suspend () -> HomeListing): HomeListing =
            try {
                build()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                note(SafeLine.of(UiLines.HOME_LISTING_BUILD_FAILED, Arg.failure(e)))
                previous
            }

        suspend fun build(
            inputs: ListingInputs,
            keys: RecordingKeys,
            search: NumberSearch.Context,
            note: (SafeLine) -> Unit = {},
            onChunk: () -> Unit = {},
        ): HomeListing {
            ListingThreadProbe.note()
            val typed = inputs.contactQuery.trim()
            val variants = NumberSearch.variants(typed, search)
            if (variants.assumedTrunkZero && assumedTrunkLogged.compareAndSet(false, true)) {
                note(SafeLine.of(UiLines.NUMBER_SEARCH_REGION_UNKNOWN))
            }
            val appFilters = appOptions(keys, onChunk)
            val ranked = rank(inputs, keys, typed, variants, onChunk)
            val dates = dates(keys, onChunk)
            val settled = inputs.hasLoaded && !inputs.seeding
            val total = keys.rows.size
            val listed = ranked.size
            return HomeListing(
                basis = if (inputs.hasLoaded) Basis.Loaded else Basis.NotLoaded,
                rows = ranked.map { it.first },
                reasons = if (inputs.contactQuery.isBlank()) emptyMap() else ranked.associate { (item, why) -> item.displayName to why!! },
                emptyState = RecordingsEmptyState.of(
                    totalRecordings = total,
                    listedRecordings = listed,
                    searchTyped = inputs.contactQuery.isNotBlank(),
                    filtersActive = hasActiveFilters(inputs),
                    seeding = inputs.seeding,
                ),
                dates = dates,
                tags = tags(inputs),
                suggestions = suggestions(keys, typed),
                callHistory = if (inputs.callsView) callHistory(inputs, typed, variants, onChunk) else null,
                appFilters = appFilters,
                invalidDateFilter = inputs.dateFilter?.takeIf { settled && it !in dates },
                invalidAppFilter = inputs.appFilter?.takeIf { settled && appFilters.none { o -> o.key == it } },
            )
        }

        fun hasActiveFilters(inputs: ListingInputs): Boolean =
            inputs.sourceFilter != SourceFilter.ALL || inputs.directionFilter != DirectionFilter.ALL ||
                inputs.dateFilter != null || inputs.tagFilter != null || inputs.favouritesOnly || inputs.appFilter != null

        private suspend fun appOptions(keys: RecordingKeys, onChunk: () -> Unit): List<AppFilterOption> {
            val byKey = LinkedHashMap<String, AppFilterOption>()
            keys.rows.forEachIndexed { i, row ->
                checkpoint(i, onChunk)
                val key = row.origin.key
                val seen = byKey[key]
                val label = (row.origin as? CallOrigin.App)?.label
                byKey[key] = if (seen == null) AppFilterOption(key, row.origin, label, 1) else seen.copy(count = seen.count + 1)
            }
            return byKey.values.sortedWith(compareByDescending<AppFilterOption> { it.count }.thenBy { it.key })
        }

        private suspend fun dates(keys: RecordingKeys, onChunk: () -> Unit): List<String> {
            val seen = LinkedHashSet<String>()
            keys.rows.forEachIndexed { i, row ->
                checkpoint(i, onChunk)
                seen += row.dayKey
            }
            return seen.toList()
        }

        /**
         * Every tag in use, most-used first then alphabetically, from every assignment rather than only the listed recordings: narrowing
         * the offered tags as other facets narrow the list would make a tag vanish at the moment somebody went looking for it.
         */
        private fun tags(inputs: ListingInputs): List<String> =
            inputs.tagsByRecording.values.flatten()
                .groupingBy { it }.eachCount()
                .entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.key })
                .map { it.key }

        /**
         * The names the search line offers to complete the query with: the contacts that have recordings and contain what was typed,
         * A to Z, at most [MAX_CONTACT_SUGGESTIONS]. Nothing for an empty query, and nothing once the query IS a name. Names only, from
         * the recordings and not the contact book: a name with no recording behind it would complete to an empty list.
         */
        private fun suggestions(keys: RecordingKeys, typed: String): List<String> {
            if (typed.isEmpty()) return emptyList()
            val names = keys.rows.mapNotNull { suggestionName(it.item) }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
            val matching = names.filter { it.contains(typed, ignoreCase = true) }
            if (matching.size == 1 && matching[0].equals(typed, ignoreCase = true)) return emptyList()
            return matching.take(MAX_CONTACT_SUGGESTIONS)
        }

        private fun suggestionName(item: RecordingItem): String? =
            item.contactName ?: item.number?.takeUnless { it.isBlank() || isPhoneNumber(it) }

        private fun isPhoneNumber(text: String): Boolean = text.all { it.isDigit() || it in "+-() .*#" }

        private suspend fun rank(
            inputs: ListingInputs,
            keys: RecordingKeys,
            typed: String,
            variants: NumberSearch.Variants,
            onChunk: () -> Unit,
        ): List<Pair<RecordingItem, RecordingSearch.Why?>> {
            val filtered = ArrayList<RecordingKeys.Row>()
            keys.rows.forEachIndexed { i, row ->
                checkpoint(i, onChunk)
                val item = row.item
                if (matchesSource(inputs.sourceFilter, item) &&
                    matchesDirection(inputs.directionFilter, item) &&
                    (inputs.dateFilter == null || row.dayKey == inputs.dateFilter) &&
                    (inputs.appFilter == null || row.origin.key == inputs.appFilter) &&
                    (inputs.tagFilter == null || inputs.tagsByRecording[item.displayName]?.contains(inputs.tagFilter) == true) &&
                    (!inputs.favouritesOnly || item.displayName in inputs.favourites)
                ) filtered += row
            }
            val items = filtered.map { it.item }
            val sorted = when (inputs.sortOrder) {
                RecordingSort.NEWEST -> items
                RecordingSort.OLDEST -> items.sortedBy { it.startedAtMillis ?: it.lastModified }
                RecordingSort.NAME -> items.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { sortName(it) })
                // Unknown length (null) sorts last, not as zero.
                RecordingSort.LONGEST -> items.sortedByDescending { it.durationSeconds ?: -1L }
            }
            if (inputs.contactQuery.isBlank()) return sorted.map { it to null }
            val digitsByItem = java.util.IdentityHashMap<RecordingItem, String>(filtered.size)
            filtered.forEach { digitsByItem[it.item] = it.digits }
            return RecordingSearch.ranked(sorted) { item ->
                RecordingSearch.classify(
                    query = inputs.contactQuery,
                    nameMatches = matchesContact(item, digitsByItem[item].orEmpty(), typed, variants),
                    tags = inputs.tagsByRecording[item.displayName],
                    content = inputs.contentHits[item.displayName],
                )
            }
        }

        /** Whether [item]'s contact key contains what is typed, or its number does in either form (N2-107); every recording for nothing typed. */
        private fun matchesContact(item: RecordingItem, digits: String, typed: String, variants: NumberSearch.Variants): Boolean =
            typed.isEmpty() || contactKey(item).contains(typed, ignoreCase = true) || numberMatches(item.number, digits, typed, variants)

        /**
         * The stored number as a second way in once a contact has a name (the key is then the name only). Dialler punctuation in what was
         * typed is ignored; punctuation alone matches nothing; a national and an international form find each other ([NumberSearch]).
         */
        private fun numberMatches(number: String?, digits: String, typed: String, variants: NumberSearch.Variants): Boolean {
            if (number.isNullOrBlank()) return false
            if (number.contains(typed, ignoreCase = true)) return true
            return !variants.isEmpty && NumberSearch.matches(digits, variants)
        }

        /** What a NAME sort orders by: the contact, else the number/name slot, else the file name. */
        private fun sortName(item: RecordingItem): String = item.contactName ?: item.number?.takeUnless { it.isBlank() } ?: item.displayName

        private fun matchesSource(filter: SourceFilter, item: RecordingItem): Boolean = when (filter) {
            SourceFilter.ALL -> true
            SourceFilter.LOCAL -> item.source == RecordingSource.LOCAL || item.source == RecordingSource.BOTH
            SourceFilter.DRIVE -> item.source == RecordingSource.DRIVE || item.source == RecordingSource.BOTH
        }

        private fun matchesDirection(filter: DirectionFilter, item: RecordingItem): Boolean = when (filter) {
            DirectionFilter.ALL -> true
            DirectionFilter.INCOMING -> item.direction == RecordingDirection.INCOMING
            DirectionFilter.OUTGOING -> item.direction == RecordingDirection.OUTGOING
        }

        /**
         * The "All calls" rows: the call log lined up with the recordings, narrowed by the chip and the search line (name,
         * number in either form, or cached name). The app filter does NOT apply here (G11-B r1 #1): its chip is drawn only above the
         * recordings list, so a filter that narrowed this view would hide rows with nothing on screen to clear it.
         */
        private suspend fun callHistory(
            inputs: ListingInputs,
            typed: String,
            variants: NumberSearch.Variants,
            onChunk: () -> Unit,
        ): List<CallHistory.Entry> {
            val all = CallHistory.build(
                inputs.phoneCalls, inputs.recordings,
                startOf = { it.startedAtMillis },
                isPhoneCall = { RecordingsRepository.isCarrierCall(it.displayName) },
            )
            val q = typed.lowercase()
            val out = ArrayList<CallHistory.Entry>()
            CallHistory.filter(all, inputs.callFilter).forEachIndexed { i, entry ->
                checkpoint(i, onChunk)
                if (q.isNotEmpty() && !entryMatchesText(entry, q, variants)) return@forEachIndexed
                out += entry
            }
            return out
        }

        private fun entryMatchesText(entry: CallHistory.Entry, q: String, variants: NumberSearch.Variants): Boolean {
            val words: List<String?>
            val numbers: List<String?>
            when (entry) {
                is CallHistory.Entry.NotRecorded -> {
                    words = listOf(entry.call.cachedName, entry.call.number)
                    numbers = listOf(entry.call.number)
                }
                is CallHistory.Entry.Recorded<*> -> {
                    val rec = entry.recording as? RecordingItem
                    words = listOf(rec?.contactName, rec?.number, rec?.voipApp, entry.call?.cachedName)
                    numbers = listOf(rec?.number, entry.call?.number)
                }
            }
            if (words.any { it != null && it.lowercase().contains(q) }) return true
            return !variants.isEmpty && numbers.any { it != null && NumberSearch.matches(PhoneNumberManager.asciiDigits(it), variants) }
        }
    }
}
