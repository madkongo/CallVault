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
import com.baba.callvault.utils.runCatchingSuspend

/**
 * The ONE rule for "may the clean-up delete this file?" as far as the user's marks go (BabApps #431). Built once per
 * sweep and per folder; used by the retention sweep (age and size cap) and by [UnstarRisk], so the question asked at an
 * unstar and the sweep agree.
 *
 * A file is protected when ANY of these holds:
 *  - **(a)** its name is in the database's star set;
 *  - **(b)** the sidecar of the same name says starred, and its content key matches the file's, or the key cannot be checked;
 *  - **(c)** a starred sidecar anywhere in the folder carries this file's content key (the file was renamed or moved
 *    outside the app). The size is compared first, so the file is hashed only on a size match;
 *  - **(d)** its size equals the size of a parked forgotten record that is starred;
 *  - **(e)** a sidecar of the same base name exists but is unreadable (IO error, torn JSON, a newer schema), or was not
 *    read yet this run;
 *  - **(f)** its ledger row is dirty and the database says starred.
 *
 * A name whose ledger row is dirty has its sidecar ignored for (b) and (c): the database holds a change the sidecar has
 * not got yet, and the database wins (an unstar must not be undone by a stale file).
 *
 * Fail-safe: [load] returns **null** when the folder's `.json` listing fails or is still loading, or the database cannot be
 * read. The caller then deletes NOTHING in that folder this run. A file whose content key cannot be read is protected.
 */
class DurableKeep internal constructor(
    private val dbStarred: Set<String>,
    private val dirtyNames: Set<String>,
    private val facts: List<SidecarFact>,
    private val parkedStarredSizes: Set<Long>,
    /** Bases of sidecars not read this run (budget), protected like unreadable ones. */
    private val unreadBases: Set<String> = emptySet(),
) {

    /** One sidecar in the folder, by the base name of the audio it sits beside. */
    data class SidecarFact(val base: String, val read: UserRead)

    private val dirtyBases = dirtyNames.mapTo(HashSet()) { baseOf(it) }

    private val live = facts.filter { it.base !in dirtyBases }

    private val starredByBase: Map<String, List<String?>> = live
        .mapNotNull { f -> (f.read as? UserRead.Present)?.takeIf { it.block.starred }?.let { f.base to it.block.contentKey } }
        .groupBy({ it.first }, { it.second })

    private val unreadableBases: Set<String> =
        facts.filter { it.read is UserRead.Unreadable }.mapTo(HashSet()) { it.base } + unreadBases

    private val starredKeys: Set<String> = starredByBase.values.flatten().filterNotNull().toSet()

    private val starredKeySizes: Set<Long> = starredKeys.mapNotNull { sizeOfKey(it) }.toSet()

    /** [contentKeyOf] reads the file's key; it is called only when a size match or a same-name sidecar makes it matter. */
    fun protects(name: String, sizeBytes: Long?, contentKeyOf: () -> String?): Boolean {
        if (name in dbStarred) return true // (a), and (f): a dirty row that is starred is in the same set
        val base = baseOf(name)
        if (base in unreadableBases) return true // (e)
        starredByBase[base]?.let { keys -> // (b)
            val fileKey = contentKeyOf()
            if (fileKey == null || keys.any { it == null || it == fileKey }) return true
        }
        if (starredKeys.isNotEmpty() && (sizeBytes == null || sizeBytes in starredKeySizes)) { // (c)
            val key = contentKeyOf() ?: return true
            if (key in starredKeys) return true
        }
        if (sizeBytes != null && sizeBytes in parkedStarredSizes) return true // (d)
        return false
    }

    /** Protection for a catalogue [entry]'s copy of [sizeBytes] at [uri], reading its key from the fingerprint first. */
    fun protectsEntry(context: Context, entry: RecordingEntry, uri: String?, sizeBytes: Long?): Boolean =
        protects(entry.displayName, sizeBytes) { keyFor(context, entry.fingerprint, uri, sizeBytes) }

    companion object {

        private const val TAG = "CV:DurableKeep"
        private const val DAY_MS = 24L * 60 * 60 * 1000

        /** Sidecar reads per sweep that were not cached; the rest are protected until a later sweep has read them. */
        const val MAX_READS_PER_RUN = 1500

        /** Larger than this is not a sidecar of ours (a BCR file with details is a few KB). */
        private const val MAX_SIDECAR_BYTES = 256 * 1024

        /** The storage behind [load]; tests swap it for an in-memory folder. */
        @Volatile
        internal var ioFactory: (Context) -> SidecarFolderIo = { SafSidecarFolderIo(it) }

        internal fun baseOf(name: String) = name.substringBeforeLast('.', name)

        /** The size inside a content key (`v1:<size>:<hash>`), or null. */
        internal fun sizeOfKey(key: String): Long? = key.split(':').getOrNull(1)?.toLongOrNull()

        internal fun keyFor(context: Context, fingerprint: String?, uri: String?, sizeBytes: Long?): String? {
            val known = FileFingerprint.parse(fingerprint)?.takeIf { sizeBytes == null || it.size == sizeBytes }?.contentKey()
            if (known != null) return known
            if (uri == null || sizeBytes == null || sizeBytes <= 0L) return null
            return FileFingerprint.of(context, Uri.parse(uri), sizeBytes, 0L)?.contentKey()
        }

        /**
         * The keep for one [folder] (null = no folder set, so no sidecars to read), or null when it cannot be built safely:
         * the caller must then delete nothing in that folder this run. The reason is logged always-on, counts only.
         */
        suspend fun load(context: Context, folder: Uri?, now: Long = System.currentTimeMillis()): DurableKeep? {
            val tdb = if (TranscriptDatabase.exists(context)) TranscriptDatabase.get(context) else null
            val starred = runCatchingSuspend { FavouriteRepository.snapshot(context).toSet() }.getOrElse {
                AppLogger.w(TAG, "Could not read the starred recordings: ${it.javaClass.simpleName}")
                UsbDebuggingEvents.record(context, "keep: the star list could not be read; nothing is deleted this run")
                return null
            }
            val dirty = runCatchingSuspend { tdb?.userSyncDao()?.dirtyNames().orEmpty().toSet() }.getOrElse {
                UsbDebuggingEvents.record(context, "keep: the sidecar ledger could not be read; nothing is deleted this run")
                return null
            }
            val parked = parkedStarredSizes(context, starred)
            val empty = DurableKeep(starred, dirty, emptyList(), parked)
            if (folder == null) return empty

            val io = ioFactory(context)
            val listing = io.list(folder) ?: run {
                UsbDebuggingEvents.record(context, "keep: a storage folder's sidecars could not be listed (or the provider is still loading it); nothing is deleted in it this run")
                return null
            }
            val cacheDao = RecordingDatabase.get(context).sidecarCacheDao()
            val cached = runCatchingSuspend { cacheDao.all().associateBy { it.docId } }.getOrDefault(emptyMap())
            val facts = mutableListOf<SidecarFact>()
            val unread = HashSet<String>()
            val fresh = mutableListOf<SidecarCacheEntry>()
            var reads = 0
            listing.names.forEachIndexed { i, fileName ->
                if (!fileName.endsWith(".json", ignoreCase = true)) return@forEachIndexed
                val base = baseOf(fileName)
                val size = listing.sizes.getOrNull(i) ?: -1L
                if (size > MAX_SIDECAR_BYTES) return@forEachIndexed
                val docId = listing.uris[i].toString()
                val hit = cached[docId]?.takeIf { it.size == size && now - it.lastModified in 0..DAY_MS }
                if (hit != null) {
                    facts += SidecarFact(base, if (hit.starred) UserRead.Present(com.baba.callvault.data.userdata.UserBlock(hit.contentKey, true, emptyList(), 0L, 0L)) else UserRead.NoInfo)
                    fresh += hit
                    return@forEachIndexed
                }
                if (reads >= MAX_READS_PER_RUN) { unread += base; return@forEachIndexed }
                reads++
                val read = UserBlockFormat.read(io.read(listing.uris[i]))
                facts += SidecarFact(base, read)
                if (read !is UserRead.Unreadable) {
                    val block = (read as? UserRead.Present)?.block
                    fresh += SidecarCacheEntry(docId, now, size, block?.starred == true, block?.contentKey, block?.tags.hashCode())
                }
            }
            runCatchingSuspend { cacheDao.clear(); cacheDao.upsertAll(fresh) }
                .onFailure { AppLogger.w(TAG, "Could not save the sidecar cache: ${it.javaClass.simpleName}") }
            if (unread.isNotEmpty()) UsbDebuggingEvents.record(context, "keep: ${unread.size} sidecar(s) not read this run; their calls are kept until they are")
            return DurableKeep(starred, dirty, facts, parked, unread)
        }

        /** Sizes of parked (forgotten) records that are starred: a renamed starred call must be kept even if nothing found it again. */
        private suspend fun parkedStarredSizes(context: Context, starred: Set<String>): Set<Long> = runCatchingSuspend {
            ForgottenRecordings.all(context).filter { it.key in starred }
                .mapNotNull { FileFingerprint.parse(it.fingerprint)?.size ?: it.size }.toSet()
        }.getOrDefault(emptySet())
    }
}
