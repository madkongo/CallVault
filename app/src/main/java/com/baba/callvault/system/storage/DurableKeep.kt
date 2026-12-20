/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.recordings.ForgottenRecordings
import com.baba.callvault.data.recordings.FileFingerprint
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.SidecarCacheEntry
import com.baba.callvault.data.transcripts.FavouriteRepository
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.userdata.SafSidecarFolderIo
import com.baba.callvault.data.userdata.SidecarFolderIo
import com.baba.callvault.data.userdata.UserBlockFormat
import com.baba.callvault.data.userdata.UserRead
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines
import com.baba.callvault.utils.runCatchingSuspend

/**
 * The ONE rule for "may the clean-up delete this file?" as far as the user's marks go (BabApps #431). Built once per
 * sweep and per folder; used by the retention sweep (age and size cap) and by [UnstarRisk], so the question asked at an
 * unstar and the sweep agree.
 *
 * A MARK is a star or any tag (a collection, #690 D16): wherever this says "marked", both count, in ONE place, so the age
 * pass, the size cap and [UnstarRisk] all keep a call in a collection exactly as they keep a starred one.
 *
 * A file is protected when ANY of these holds:
 *  - **(a)** its name is in the database's marked set (starred, or carrying a tag);
 *  - **(b)** the sidecar of the same name says marked (starred or tagged), and its content key matches the file's, or the key cannot be checked;
 *  - **(c)** a marked sidecar anywhere in the folder carries this file's content key (the file was renamed or moved
 *    outside the app). The size is compared first, so the file is hashed only on a size match;
 *  - **(d)** its size equals the size of a parked forgotten record that is marked;
 *  - **(e)** a sidecar of the same base name exists but is unreadable (IO error, torn JSON, a newer schema), or was not
 *    read yet this run;
 *  - **(f)** its ledger row is dirty and the database says starred (part of (a): the star set holds it);
 *  - **(g)** its sidecar has not been compared with the database yet (the persisted reconcile queue), or an orphan sidecar
 *    could not be read this run (it may hold this file's key).
 *
 * A name with an UNSTAR INTENT in the ledger (the user's own unstar, not yet in every sidecar) has its sidecar ignored for
 * (b) and (c): the database wins. A merely dirty row does not: only an explicit unstar clears a star (round 2, H1).
 *
 * **What is read.** Only the sidecars of the bases the caller names as candidates this run ([load]'s `readBases`), plus orphans;
 * everything else comes from the cache, keyed by document, size and last-modified, kept per folder. A candidate whose sidecar
 * is not cached and over the read budget is protected; it stays uncached, so the next run reads it first.
 *
 * Fail-safe: [load] returns **null** when the folder's `.json` listing fails or is still loading, or the database cannot be
 * read. The caller then deletes NOTHING in that folder this run. A file whose content key cannot be read is protected.
 *
 * **Both folders vote on every copy (row 27, BabApps #528).** The retention sweep also asks the OTHER folder's rule about a copy
 * (a device copy against Drive's marks, and the reverse), and an unreadable other folder (null rule) keeps the copy. This is
 * intended: it overrides round 4 M1 (an unreachable folder no longer holds back the reachable one's clean-up) for the retention
 * sweep, because a delete that the other folder's star or unreadable sidecar would have kept is the costly mistake. The price is
 * that a Drive folder whose sidecar listing fails (KEEP_LISTING_UNREADABLE) also stops the device age pass and size cap in Both
 * mode for that run; the kept counts are logged always-on (RETENTION_KEPT_OTHER_FOLDER_*).
 */
class DurableKeep internal constructor(
    private val dbStarred: Set<String>,
    private val dirtyNames: Set<String>,
    private val facts: List<SidecarFact>,
    private val parkedMarkedSizes: Set<Long>,
    /** Bases of sidecars not read this run (budget), protected like unreadable ones. */
    private val unreadBases: Set<String> = emptySet(),
    /** Names whose sidecar has not been compared with the database yet (the reconcile queue): protected until it has. */
    private val reconcilePending: Set<String> = emptySet(),
    /** Some orphan sidecar (no audio of its name) could not be read: it may hold the key of any file here, so every file is kept this run. */
    private val blanket: Boolean = false,
    /** Names carrying at least one tag in the database (parked `forgotten:` keys included): marked like a star (#690 D16). */
    private val dbTagged: Set<String> = emptySet(),
) {

    /** Why a copy is kept, for the run's counts line (#690 D24). */
    enum class Why { STAR, COLLECTION, SIDECAR }

    /** One sidecar in the folder, by the base name of the audio it sits beside. */
    data class SidecarFact(val base: String, val read: UserRead)

    private val dirtyBases = dirtyNames.mapTo(HashSet()) { baseOf(it) }

    private val live = facts.filter { it.base !in dirtyBases }

    private val starredByBase: Map<String, List<String?>> = live
        .mapNotNull { f -> (f.read as? UserRead.Present)?.takeIf { isMarked(it.block) }?.let { f.base to it.block.contentKey } }
        .groupBy({ it.first }, { it.second })

    private val unreadableBases: Set<String> =
        facts.filter { it.read is UserRead.Unreadable }.mapTo(HashSet()) { it.base } + unreadBases

    private val starredKeys: Set<String> = starredByBase.values.flatten().filterNotNull().toSet()

    private val starredKeySizes: Set<Long> = starredKeys.mapNotNull { sizeOfKey(it) }.toSet()

    /** [contentKeyOf] reads the file's key; it is called only when a size match or a same-name sidecar makes it matter. */
    fun protects(name: String, sizeBytes: Long?, contentKeyOf: () -> String?): Boolean = whyProtects(name, sizeBytes, contentKeyOf) != null

    /** The reason [protects] keeps this file, or null when it does not: a database star, a database tag only, or any other rule. */
    fun whyProtects(name: String, sizeBytes: Long?, contentKeyOf: () -> String?): Why? {
        if (name in dbStarred) return Why.STAR // (a), and (f): a dirty row that is starred is in the same set
        if (name in dbTagged) return Why.COLLECTION // (a) for a tag (#690 D16)
        if (blanket || name in reconcilePending) return Why.SIDECAR // (g)
        val base = baseOf(name)
        if (base in unreadableBases) return Why.SIDECAR // (e)
        starredByBase[base]?.let { keys -> // (b)
            val fileKey = contentKeyOf()
            if (fileKey == null || keys.any { it == null || it == fileKey }) return Why.SIDECAR
        }
        if (starredKeys.isNotEmpty() && (sizeBytes == null || sizeBytes in starredKeySizes)) { // (c)
            val key = contentKeyOf() ?: return Why.SIDECAR
            if (key in starredKeys) return Why.SIDECAR
        }
        if (sizeBytes != null && sizeBytes in parkedMarkedSizes) return Why.SIDECAR // (d)
        return null
    }

    /** Protection for a catalogue [entry]'s copy of [sizeBytes] at [uri], reading its key from the fingerprint first. */
    fun protectsEntry(context: Context, entry: RecordingEntry, uri: String?, sizeBytes: Long?): Boolean =
        whyProtectsEntry(context, entry, uri, sizeBytes) != null

    /** [whyProtects] for a catalogue [entry]'s copy, as [protectsEntry] reads it. */
    fun whyProtectsEntry(context: Context, entry: RecordingEntry, uri: String?, sizeBytes: Long?): Why? =
        whyProtects(entry.displayName, sizeBytes) { keyFor(context, entry.fingerprint, uri, sizeBytes) }

    companion object {

        private const val TAG = "CV:DurableKeep"

        /** Sidecar reads per sweep that were not cached; the rest are protected until a later sweep has read them. */
        const val MAX_READS_PER_RUN = 1500

        /** Larger than this is not a sidecar of ours (a BCR file with details is a few KB). */
        private const val MAX_SIDECAR_BYTES = 256 * 1024

        /** The storage behind [load]; tests swap it for an in-memory folder. */
        @Volatile
        internal var ioFactory: (Context) -> SidecarFolderIo = { SafSidecarFolderIo(it) }

        internal fun baseOf(name: String) = name.substringBeforeLast('.', name)

        /**
         * Cache rows of this build start with this (#690 D18): their `starred` column means MARKED. Rows without it were written
         * by older builds, where it meant the star only, so they are never trusted and are deleted at every [load].
         */
        const val CACHE_PREFIX = "k2:"

        /** A sidecar block marks its call when it is starred or carries any tag (#690 D17). */
        internal fun isMarked(block: com.baba.callvault.data.userdata.UserBlock): Boolean = block.starred || block.tags.isNotEmpty()

        /** The size inside a content key (`v1:<size>:<hash>`), or null. */
        internal fun sizeOfKey(key: String): Long? = key.split(':').getOrNull(1)?.toLongOrNull()

        internal fun keyFor(context: Context, fingerprint: String?, uri: String?, sizeBytes: Long?): String? {
            val known = FileFingerprint.parse(fingerprint)?.takeIf { sizeBytes == null || it.size == sizeBytes }?.contentKey()
            if (known != null) return known
            if (uri == null || sizeBytes == null || sizeBytes <= 0L) return null
            return FileFingerprint.of(context, Uri.parse(uri), sizeBytes, 0L)?.contentKey()
        }

        /** Marks a cached entry for a sidecar whose content cannot be parsed (same bytes: still unreadable, so not read again). */
        private const val UNREADABLE_MARK = -1

        /**
         * The keep for one [folder] (null = no folder set, so no sidecars to read), or null when it cannot be built safely:
         * the caller must then delete nothing in that folder this run. The reason is logged always-on, counts only.
         *
         * @param readBases the audio bases (name without extension) that are deletion candidates this run, or null for every
         *   base. Their uncached sidecars are read, up to [maxReads]; an empty set reads nothing (a tap on a star: cache only).
         */
        suspend fun load(
            context: Context,
            folder: Uri?,
            now: Long = System.currentTimeMillis(),
            readBases: Set<String>? = null,
            maxReads: Int = MAX_READS_PER_RUN,
        ): DurableKeep? {
            val tdb = if (TranscriptDatabase.exists(context)) TranscriptDatabase.get(context) else null
            val starred = runCatchingSuspend { FavouriteRepository.snapshot(context).toSet() }.getOrElse {
                AppLogger.w(TAG, "Could not read the starred recordings: ${it.javaClass.simpleName}")
                UsbDebuggingEvents.record(context, SafeLine.of(RescueLines.KEEP_STAR_LIST_UNREADABLE))
                return null
            }
            val ledger = runCatchingSuspend {
                val dao = tdb?.userSyncDao()
                // Protected by (g) only while THIS folder's check of the call is open: a call already checked here is not held back by
                // another folder that cannot be read (round 4, M1). A folder is keyed by its URI, so a reconnected different one starts open.
                val checkedHere = if (folder == null) emptySet() else tdb?.folderStateDao()?.checkedNames(folder.toString()).orEmpty().toSet()
                (dao?.intentNames().orEmpty().toSet()) to (dao?.reconcilePendingNames().orEmpty().toSet() - checkedHere)
            }.getOrElse {
                UsbDebuggingEvents.record(context, SafeLine.of(RescueLines.KEEP_LEDGER_UNREADABLE))
                return null
            }
            // No transcripts database: no tags, not a failure, and the read never creates it (C164, #690 D16).
            val tagged = runCatchingSuspend { tdb?.tagDao()?.allTagged().orEmpty().toSet() }.getOrElse {
                AppLogger.w(TAG, "Could not read the tagged recordings: ${it.javaClass.simpleName}")
                UsbDebuggingEvents.record(context, SafeLine.of(RescueLines.KEEP_TAG_LIST_UNREADABLE))
                return null
            }
            val parked = parkedMarkedSizes(context, starred + tagged)
            val empty = DurableKeep(starred, ledger.first, emptyList(), parked, emptySet(), ledger.second, dbTagged = tagged)
            if (folder == null) return empty

            val io = ioFactory(context)
            val listing = io.list(folder) ?: run {
                UsbDebuggingEvents.record(context, SafeLine.of(RescueLines.KEEP_LISTING_UNREADABLE))
                return null
            }
            val cacheDao = RecordingDatabase.get(context).sidecarCacheDao()
            // The exact tree: a sibling tree whose id starts the same way ("Rec" and "Rec2") is another folder's cache (round 3, N5).
            val prefix = CACHE_PREFIX + folder.toString().substringBefore("/document/") + "/document/"
            // Rows from older builds (star only) go first, every load (one indexed statement, #690 D18).
            runCatchingSuspend { cacheDao.deleteUnversioned() }.onFailure { AppLogger.w(TAG, "Could not drop the old sidecar cache: ${it.javaClass.simpleName}") }
            val cached = runCatchingSuspend { cacheDao.all().filter { it.docId.startsWith(prefix) }.associateBy { it.docId } }.getOrDefault(emptyMap())
            val audioBases = HashSet<String>()
            listing.names.forEach { if (!it.endsWith(".json", ignoreCase = true)) audioBases += baseOf(it) }
            val facts = mutableListOf<SidecarFact>()
            val unread = HashSet<String>()
            val seenIds = HashSet<String>()
            val fresh = mutableListOf<SidecarCacheEntry>()
            var reads = 0
            var orphanUnread = false
            listing.names.forEachIndexed { i, fileName ->
                if (!fileName.endsWith(".json", ignoreCase = true)) return@forEachIndexed
                val base = baseOf(fileName)
                val size = listing.sizes.getOrNull(i) ?: -1L
                if (size > MAX_SIDECAR_BYTES) return@forEachIndexed
                val docId = CACHE_PREFIX + listing.uris[i].toString()
                seenIds += docId
                val modified = listing.lastModified.getOrNull(i) ?: -1L
                // Valid only for the same size AND the same last-modified: a provider that gives no time never gets a hit.
                val hit = cached[docId]?.takeIf { modified >= 0L && it.size == size && it.lastModified == modified }
                if (hit != null) {
                    facts += SidecarFact(
                        base,
                        when {
                            hit.tagsHash == UNREADABLE_MARK -> UserRead.Unreadable("cached")
                            hit.starred -> UserRead.Present(com.baba.callvault.data.userdata.UserBlock(hit.contentKey, true, emptyList(), 0L, 0L))
                            else -> UserRead.NoInfo
                        },
                    )
                    return@forEachIndexed
                }
                val isOrphan = base !in audioBases
                // Not a candidate and not cached: not this run's business.
                if (readBases != null && base !in readBases && (!isOrphan || readBases.isEmpty())) return@forEachIndexed
                if (reads >= maxReads) {
                    if (isOrphan) orphanUnread = true else unread += base
                    return@forEachIndexed
                }
                reads++
                val text = io.read(listing.uris[i])
                val read = UserBlockFormat.read(text)
                facts += SidecarFact(base, read)
                when {
                    // An IO failure is not cached: it may be gone next time. Content that cannot be parsed is the same until the file changes.
                    read is UserRead.Unreadable && text == null -> Unit
                    read is UserRead.Unreadable -> if (modified >= 0L) fresh += SidecarCacheEntry(docId, modified, size, false, null, UNREADABLE_MARK)
                    modified >= 0L -> {
                        val block = (read as? UserRead.Present)?.block
                        fresh += SidecarCacheEntry(docId, modified, size, block != null && isMarked(block), block?.contentKey, block?.tags.hashCode())
                    }
                }
            }
            // Kept per folder: this folder's rows that are gone from its listing go, every other folder's rows stay.
            runCatchingSuspend {
                (cached.keys - seenIds).chunked(500).forEach { cacheDao.deleteIds(it) }
                if (fresh.isNotEmpty()) cacheDao.upsertAll(fresh)
            }.onFailure { AppLogger.w(TAG, "Could not save the sidecar cache: ${it.javaClass.simpleName}") }
            if (unread.isNotEmpty() || orphanUnread) {
                UsbDebuggingEvents.record(context, SafeLine.of(RescueLines.KEEP_UNREAD, Arg.count(unread.size)))
            }
            return DurableKeep(starred, ledger.first, facts, parked, unread, ledger.second, blanket = orphanUnread, dbTagged = tagged)
        }

        /** Sizes of parked (forgotten) records that are marked: a renamed starred or tagged call must be kept even if nothing found it again. */
        private suspend fun parkedMarkedSizes(context: Context, marked: Set<String>): Set<Long> = runCatchingSuspend {
            ForgottenRecordings.all(context).filter { it.key in marked }
                .mapNotNull { FileFingerprint.parse(it.fingerprint)?.size ?: it.size }.toSet()
        }.getOrDefault(emptySet())
    }
}
