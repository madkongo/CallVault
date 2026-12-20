/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

/**
 * Collections (#690): a collection IS a tag, shown as a folder; Starred is the star's own pseudo-collection. Nothing here is
 * stored: every card and count is worked out from the tags, the stars and the UNFILTERED rows the three library pages are built
 * from (D10), so a card counts exactly the rows its tabs show. Pure, for the JVM tests.
 */
object Collections {

    /** The rows the three pages would show with no filter and no search (D10): what a collection is intersected with. */
    data class Sources(
        val recordings: Set<String>,
        val transcripts: Set<String>,
        val summaries: Set<String>,
    ) {
        val all: Set<String> get() = recordings + transcripts + summaries
    }

    /**
     * One folder card. [tag] null is Starred. [calls] = every distinct call its three tabs show. [nameClashesStarred]: an existing tag
     * whose key is Starred's (made before #690), shown as a normal card that asks to be renamed (D6).
     */
    data class Card(
        val tag: String?,
        val recordings: Int,
        val transcripts: Int,
        val summaries: Int,
        val calls: Int,
        val nameClashesStarred: Boolean = false,
    ) {
        val isStarred: Boolean get() = tag == null
    }

    /** The keys a new name or a rename may not have: the localized "Starred" and the English word (D6). */
    fun refusedKeys(starredLabel: String): Set<String> = setOf(TagName.key(starredLabel.trim()), TagName.key("starred"))

    /** Which members of a collection the tabs show, by tab (D10). */
    fun counted(members: Set<String>, sources: Sources, tag: String?, clash: Boolean = false): Card {
        val recordings = members.count { it in sources.recordings }
        val transcripts = members.count { it in sources.transcripts }
        val summaries = members.count { it in sources.summaries }
        val calls = members.count { it in sources.all }
        return Card(tag, recordings, transcripts, summaries, calls, clash)
    }

    /**
     * The cards, Starred first even when empty (D9), then every tag with at least one member the pages show (D4), by name. A tag
     * on only trashed, merged-away, parked or vanished calls shows no card.
     */
    fun cards(assignments: Map<String, Set<String>>, stars: Set<String>, sources: Sources, starredLabel: String): List<Card> {
        val refused = refusedKeys(starredLabel)
        val byTag = HashMap<String, MutableSet<String>>()
        assignments.forEach { (name, tags) -> tags.forEach { byTag.getOrPut(it) { HashSet() } += name } }
        val tagCards = byTag.map { (tag, names) -> counted(names, sources, tag, TagName.key(tag) in refused) }
            .filter { it.calls > 0 }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.tag!! })
        return listOf(counted(stars, sources, null)) + tagCards
    }

    /** The Add sheet's rows: every tag but one whose key is Starred's (the add would refuse it, D6), by name (round 2 L2). */
    fun sheetTags(tags: Collection<String>, starredLabel: String): List<String> {
        val refused = refusedKeys(starredLabel)
        return tags.filterNot { TagName.key(it) in refused }.sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    /** The names carrying [tag] ([tag] null: the starred ones). */
    fun membersOf(tag: String?, assignments: Map<String, Set<String>>, stars: Set<String>): Set<String> =
        if (tag == null) stars else assignments.filterValues { tag in it }.keys

    /** What the name dialog says about [input] while it is typed (D6, D7). */
    enum class NameVerdict { OK, EMPTY, STARRED, MERGES, UNCHANGED }

    /**
     * [renaming] is the collection being renamed, or null for a new one. A name equal (by key) to another collection merges on a
     * rename (D7); for a new collection it simply adds to that one, which is [OK].
     */
    fun verdict(input: String, existing: Collection<String>, renaming: String?, starredLabel: String): NameVerdict {
        val others = existing.filterNot { it == renaming }
        val name = TagName.canonical(input, others) ?: return NameVerdict.EMPTY
        if (TagName.key(name) in refusedKeys(starredLabel)) return NameVerdict.STARRED
        if (renaming != null && name == renaming) return NameVerdict.UNCHANGED
        if (renaming != null && others.any { TagName.key(it) == TagName.key(name) }) return NameVerdict.MERGES
        return NameVerdict.OK
    }
}
