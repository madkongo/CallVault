/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.flow.combine
import com.baba.callvault.data.merge.HiddenMergeParts
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.TagCount
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.userdata.UserDataStore
import com.baba.callvault.summary.CallSummary
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.flow.Flow

/**
 * The user's own labels on their recordings.
 *
 * Tags answer the case contacts cannot: a great many calls are with numbers nobody has in an address
 * book, and *the flat*, *the insurance claim* or *dad's doctor* is how a person actually finds those
 * again. It is the best-evidenced gap in the whole product survey.
 *
 * Every read is guarded on the database existing, like the rest of this package: an install that has
 * never transcribed anything must not have a database created just to draw an empty chip row.
 */
object TagRepository {

    private const val TAG = "CV:TagRepository"

    private fun dao(context: Context) = TranscriptDatabase.get(context).tagDao()

    /** Which collection edit an always-on failure line names (#690 D25). */
    enum class EditOp { RENAME, DELETE, REMOVE }

    /** What a rename did (#690 D25). [Failed]'s error is logged by class only. */
    sealed interface RenameResult {
        data class Renamed(val name: String) : RenameResult
        data object NotATag : RenameResult
        data object Unchanged : RenameResult
        /** The new name is Starred's own (#690 D6). */
        data object Refused : RenameResult
        data class Failed(val error: Throwable) : RenameResult
    }

    /** What a bulk removal or a delete everywhere did (#690 D25). */
    sealed interface EditResult {
        data class Done(val count: Int) : EditResult
        data class Failed(val error: Throwable) : EditResult
    }

    /** What a bulk add did (#690 D2, D3). */
    sealed interface AddResult {
        data class Added(val tag: String, val added: Int, val already: Int) : AddResult
        data object NotATag : AddResult
        data object Refused : AddResult
        data class Failed(val error: Throwable) : AddResult
    }

    /**
     * Adds the tag [input] to every one of [names] in ONE transaction (#690 D2). Canonicalised here, inside the caller's FIFO item,
     * against the tags read now (D6); a name whose key is in [refusedKeys] (Starred's own) is refused and nothing is written.
     */
    suspend fun addToMany(context: Context, names: Collection<String>, input: String, refusedKeys: Set<String>): AddResult {
        val existing = runCatchingSuspend { dao(context).allTags() }.getOrElse { return AddResult.Failed(it) }
        val tag = TagName.canonical(input, existing) ?: return AddResult.NotATag
        if (TagName.key(tag) in refusedKeys) return AddResult.Refused
        return runCatchingSuspend {
            val already = UserDataStore.addTagToMany(context, names, tag)
            AddResult.Added(tag, names.size - already, already)
        }.getOrElse {
            AppLogger.w(TAG, "Could not add a tag to several recordings: ${it.javaClass.simpleName}")
            AddResult.Failed(it)
        }
    }

    /** Takes [tag] off every one of [names] in one transaction (#690 O2). Reached only through the mark-removal check. */
    suspend fun removeFromMany(context: Context, names: Collection<String>, tag: String): EditResult =
        runCatchingSuspend { EditResult.Done(UserDataStore.removeTagFromMany(context, names, tag)) as EditResult }.getOrElse {
            AppLogger.w(TAG, "Could not remove a tag from several recordings: ${it.javaClass.simpleName}")
            EditResult.Failed(it)
        }

    /** The tags on one recording. */
    fun tagsFor(context: Context, displayName: String): Flow<List<String>> =
        onceTranscriptsExist(context, emptyList()) { it.tagDao().observeFor(displayName) }

    /** Every tag in use, most-used first — the filter row. */
    fun allTags(context: Context): Flow<List<TagCount>> =
        // The empty answer until the database exists, then the live query (C164). Counted here rather
        // than in SQL so a merged-away part's kept tags (hidden for un-merge, N2) do not count.
        onceTranscriptsExist(context, emptyList()) { db ->
            db.tagDao().observeAllAssignments().combine(HiddenMergeParts.observe(context)) { rows, hidden ->
                rows.filterNot { it.displayName in hidden }
                    .groupingBy { it.tag }.eachCount()
                    .map { (tag, count) -> TagCount(tag, count) }
                    .sortedWith(compareByDescending<TagCount> { it.count }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.tag })
            }
        }

    /**
     * Which tags each recording carries, for Home's filter facet.
     *
     * A map rather than a query per tag so the list filtering stays a pure function of state, like
     * the contact and date facets it sits beside.
     */
    fun assignments(context: Context): Flow<Map<String, Set<String>>> =
        onceTranscriptsExist(context, emptyMap()) { db ->
            db.tagDao().observeAllAssignments().combine(HiddenMergeParts.observe(context)) { rows, hidden ->
                rows.filterNot { it.displayName in hidden }.groupBy { it.displayName }
                    .mapValues { (_, entries) -> entries.map { it.tag }.toSet() }
            }
        }

    /** The recordings carrying [tag], for filtering the list. */
    fun taggedWith(context: Context, tag: String): Flow<List<String>> =
        onceTranscriptsExist(context, emptyList()) { db ->
            db.tagDao().observeTagged(tag)
                .combine(HiddenMergeParts.observe(context)) { names, hidden -> names.filterNot { it in hidden } }
        }

    /**
     * Applies [input] to [displayName], and returns the tag as it was actually stored.
     *
     * The return value is not decoration: [TagName.canonical] may hand back a different spelling from
     * the one typed, because an existing tag differing only in case wins. The caller needs to know
     * what was really added so it can show that, rather than the text still sitting in the field.
     *
     * Null means the input was not a tag at all — empty, or only whitespace.
     */
    suspend fun add(context: Context, displayName: String, input: String): String? {
        val existing = runCatchingSuspend { dao(context).allTags() }.getOrDefault(emptyList())
        val tag = TagName.canonical(input, existing) ?: return null

        return runCatchingSuspend {
            UserDataStore.addTag(context, displayName, tag)
            tag
        }.getOrElse {
            // The tag itself is never logged: it is the user's word for what a private call was about.
            AppLogger.w(TAG, "Could not add a tag: ${it.message}")
            null
        }
    }

    /**
     * Renames [tag] to [input] everywhere it appears, and returns the new name.
     *
     * **The one operation that makes tagging survivable.** Without it a typo applied across twenty
     * calls can only be fixed by opening all twenty, which in practice means living with it — and one
     * misspelled tag splits a filter for good.
     *
     * Renaming onto a tag that already exists is a **merge**, and deliberately so: it is the only way
     * to repair *work* and *Work Stuff* having been coined separately. The canonicalisation excludes
     * the tag being renamed, so correcting only its capitalisation is not mistaken for a no-op.
     *
     * The result says what happened (#690 D25); a new name whose key is in [refusedKeys] (Starred's own, D6) is refused.
     */
    suspend fun rename(context: Context, tag: String, input: String, refusedKeys: Set<String> = emptySet()): RenameResult {
        val others = runCatchingSuspend { dao(context).allTags() }.getOrElse { return RenameResult.Failed(it) }
            .filterNot { it == tag }
        val renamed = TagName.canonical(input, others) ?: return RenameResult.NotATag
        if (renamed == tag) return RenameResult.Unchanged
        if (TagName.key(renamed) in refusedKeys) return RenameResult.Refused

        return runCatchingSuspend {
            UserDataStore.renameTagEverywhere(context, tag, renamed)
            RenameResult.Renamed(renamed) as RenameResult
        }.getOrElse {
            AppLogger.w(TAG, "Could not rename a tag: ${it.javaClass.simpleName}")
            RenameResult.Failed(it)
        }
    }

    /**
     * Marks the suggested [tag] on [displayName]'s summary as dismissed, so it is not offered again,
     * including after the summary is written anew (BabApps item 136). Nothing is added to
     * `recording_tags`, and the summary's search text is untouched.
     */
    suspend fun dismissSuggestion(context: Context, displayName: String, tag: String) {
        runCatchingSuspend {
            val db = TranscriptDatabase.get(context)
            val summaries = db.summaryDao()
            // Read, change and write as one step: two quick dismissals otherwise both read the same old
            // row and the second write undoes the first (C174). Room runs transactions one at a time.
            db.withTransaction {
                val entry = summaries.summary(displayName) ?: return@withTransaction
                val parsed = CallSummary.parse(entry.document) ?: return@withTransaction
                summaries.upsert(entry.copy(document = parsed.withDismissed(tag).toJson()))
            }
        }.onFailure { AppLogger.w(TAG, "Could not dismiss a suggested tag: ${it.message}") }
    }

    /** Removes [tag] from every recording carrying it. Reached only through the mark-removal check (#690 D20). */
    suspend fun deleteEverywhere(context: Context, tag: String): EditResult =
        runCatchingSuspend { EditResult.Done(UserDataStore.deleteTagEverywhere(context, tag)) as EditResult }.getOrElse {
            AppLogger.w(TAG, "Could not delete a tag: ${it.javaClass.simpleName}")
            EditResult.Failed(it)
        }

    /** Takes [tag] off [displayName]. Leaves it on every other recording that carries it. */
    suspend fun remove(context: Context, displayName: String, tag: String) {
        runCatchingSuspend { UserDataStore.removeTag(context, displayName, tag) }
            .onFailure { AppLogger.w(TAG, "Could not remove a tag: ${it.message}") }
    }
}
