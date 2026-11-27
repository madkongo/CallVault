/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

/**
 * The repair's crash-safe publish (G02-E §5d, E4, r2 N4): each step is committed to the raw's note before the next runs, so a run
 * that finds a note mid-way finishes what is missing and never makes a second copy or leaves a partial one.
 *
 * Note keys: `repairId`; before the publish `publishing`, `publishingAt`, `expectedSize`, `publishName`; right after the document is
 * created, before a byte is written, `publishingUri`; after the copy `repaired` + `repairedSize`. Matching is by size AND the content
 * key against the repaired file still kept privately (the same bytes that were published, so the `mvhd` time of a later run does not
 * matter); once that file is gone, the stored URI + size (G16 §2.4, reconciled). A name-family candidate always needs both. A document is only ever deleted by the exact URI this repair created, or as a
 * 0-byte document at the target name modified after `publishingAt` (our own empty create in the millisecond window before the
 * commit). Anything else is the user's or unknown and is never touched.
 */
class RepairPublish(private val saf: Saf, notes: Notes, keyPrefix: String = "") {

    /** [keyPrefix] namespaces every key, so two publishes of one raw (the repaired copy, "Save raw") never share state (E1-3). */
    private val notes: Notes = if (keyPrefix.isEmpty()) notes else object : Notes {
        override fun get(key: String): String? = notes.get(keyPrefix + key)
        override fun commit(changes: Map<String, String?>): Boolean = notes.commit(changes.mapKeys { keyPrefix + it.key })
    }

    /** The folder operations, over SAF in production. Every call may throw; a throw is "unknown", never "absent". */
    interface Saf {
        /** Creates [name] (or the provider's renamed variant); returns its URI and the name the provider gave. */
        fun create(name: String, mime: String): Pair<String, String>?
        /** Copies the repaired file into [uri]; true when every byte was written. */
        fun write(uri: String): Boolean
        /** The document's size, or null when it does not exist. Throws when the provider cannot say. */
        fun size(uri: String): Long?
        /** A document at [name] in the folder: its URI, size and mtime, or null when there is none. */
        fun find(name: String): Found?
        fun delete(uri: String): Boolean

        /**
         * G16 §2.4 (reconciled with "size only, because the mvhd time differs"): whether [uri] holds the same bytes as the repaired
         * file still kept privately, by content key. [Match.NO_PRIVATE_COPY] when that file is gone (then the stored URI + size is
         * enough: the URI is ours by the note). Default for fakes: no private copy.
         */
        fun contentMatches(uri: String): Match = Match.NO_PRIVATE_COPY
    }

    enum class Match { SAME, DIFFERENT, NO_PRIVATE_COPY, UNKNOWN }

    data class Found(val uri: String, val size: Long, val modifiedMs: Long)

    /** A folder call that timed out, was busy or threw: UNKNOWN, never "absent" (decision 2026-11-27). */
    class Unknown(why: String) : RuntimeException(why)

    /** The raw's note fields; each [commit] is atomic (temp, fsync, rename) and keeps every other key. */
    interface Notes {
        fun get(key: String): String?
        fun commit(changes: Map<String, String?>): Boolean
    }

    sealed interface Result {
        /** The repaired copy is in the folder at [uri] under [name]; `repaired=` is committed. */
        data class Published(val uri: String, val name: String, val resumed: Boolean) : Result
        /** Nothing settled: try again later (the folder failed, a note could not be committed, a size was unknown). */
        data class Retry(val why: String) : Result
    }

    /**
     * Publishes the repaired file of [expectedSize] bytes as [name], or resumes a publish a crash interrupted. [candidates] lists the
     * target name and its numbered variants, as the provider numbers a clash.
     */
    fun publish(repairId: String, name: String, mime: String, expectedSize: Long, nowMs: Long, candidates: (String) -> Sequence<String>): Result {
        // A finished copy: only the later steps are missing.
        notes.get(KEY_REPAIRED)?.let { uri ->
            val size = runCatching { saf.size(uri) }.getOrElse { return Result.Retry("size_unknown") }
            if (size != null && size == notes.get(KEY_REPAIRED_SIZE)?.toLongOrNull()) {
                return Result.Published(uri, notes.get(KEY_PUBLISH_NAME) ?: name, resumed = true)
            }
            // The copy is gone or changed (the user deleted it): forget it and publish again.
            if (!notes.commit(mapOf(KEY_REPAIRED to null, KEY_REPAIRED_SIZE to null, KEY_PUBLISHING_URI to null))) return Result.Retry("note")
        }
        // A copy was started: adopt it at the exact size, delete that one URI otherwise.
        notes.get(KEY_PUBLISHING_URI)?.let { uri ->
            val size = runCatching { saf.size(uri) }.getOrElse { return Result.Retry("size_unknown") }
            val expected = notes.get(KEY_EXPECTED)?.toLongOrNull()
            if (size != null && expected != null && size == expected && expected == expectedSize) {
                when (runCatching { saf.contentMatches(uri) }.getOrDefault(Match.UNKNOWN)) {
                    Match.SAME, Match.NO_PRIVATE_COPY -> return commitRepaired(uri, notes.get(KEY_PUBLISH_NAME) ?: name, size, resumed = true)
                    Match.UNKNOWN -> return Result.Retry("key_unknown")
                    Match.DIFFERENT -> Unit // ours by URI but not these bytes: deleted by that URI below, then published again
                }
            }
            if (size != null && !runCatching { saf.delete(uri) }.getOrDefault(false)) return Result.Retry("partial_not_deleted")
            if (!notes.commit(mapOf(KEY_PUBLISHING_URI to null))) return Result.Retry("note")
        }
        // The crash came between createDocument and the note commit: look at the target name and its numbered variants.
        if (notes.get(KEY_PUBLISHING) == repairId && notes.get(KEY_PUBLISHING_URI) == null) {
            val at = notes.get(KEY_PUBLISHING_AT)?.toLongOrNull() ?: Long.MAX_VALUE
            for (candidate in candidates(notes.get(KEY_PUBLISH_NAME) ?: name)) {
                val found = runCatching { saf.find(candidate) }.getOrElse { return Result.Retry("lookup_unknown") } ?: break
                when {
                    // A name-family candidate always needs size AND content key (G16 r3 N2): another file of equal size is never ours.
                    found.size == expectedSize && notes.get(KEY_EXPECTED)?.toLongOrNull() == expectedSize &&
                        runCatching { saf.contentMatches(found.uri) }.getOrDefault(Match.UNKNOWN) == Match.SAME ->
                        return commitRepaired(found.uri, candidate, found.size, resumed = true)
                    found.size == 0L && found.modifiedMs >= at -> runCatching { saf.delete(found.uri) }
                    else -> Unit // the user's or unknown: never touched
                }
            }
        }
        // A fresh publish.
        if (!notes.commit(
                mapOf(KEY_PUBLISHING to repairId, KEY_PUBLISHING_AT to nowMs.toString(), KEY_EXPECTED to expectedSize.toString(), KEY_PUBLISH_NAME to name),
            )
        ) return Result.Retry("note")
        val created = runCatching { saf.create(name, mime) }.getOrNull() ?: return Result.Retry("create_failed")
        val (uri, given) = created
        if (!notes.commit(mapOf(KEY_PUBLISHING_URI to uri, KEY_PUBLISH_NAME to given))) {
            runCatching { saf.delete(uri) } // our own empty document, by its exact URI
            return Result.Retry("note")
        }
        if (!runCatching { saf.write(uri) }.getOrDefault(false)) {
            if (runCatching { saf.delete(uri) }.getOrDefault(false)) notes.commit(mapOf(KEY_PUBLISHING_URI to null))
            return Result.Retry("write_failed")
        }
        val size = runCatching { saf.size(uri) }.getOrNull()
        if (size != expectedSize) return Result.Retry("size_mismatch") // left at publishingUri: the next run adopts or deletes it
        return commitRepaired(uri, given, size, resumed = false)
    }

    private fun commitRepaired(uri: String, name: String, size: Long, resumed: Boolean): Result =
        if (notes.commit(mapOf(KEY_REPAIRED to uri, KEY_REPAIRED_SIZE to size.toString(), KEY_PUBLISH_NAME to name))) Result.Published(uri, name, resumed)
        else Result.Retry("note")

    companion object {
        const val KEY_PUBLISHING = "publishing"
        const val KEY_PUBLISHING_AT = "publishingAt"
        const val KEY_EXPECTED = "expectedSize"
        const val KEY_PUBLISH_NAME = "publishName"
        const val KEY_PUBLISHING_URI = "publishingUri"
        const val KEY_REPAIRED = "repaired"
        const val KEY_REPAIRED_SIZE = "repairedSize"
    }
}
