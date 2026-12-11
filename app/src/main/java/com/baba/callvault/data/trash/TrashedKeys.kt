/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * What the trash hides (design §1.5 "Where hidden must be honoured"), the way [com.baba.callvault.data.merge.HiddenMergeParts]
 * hides merged parts. Phase 0, real. Two kinds of reader, with OPPOSITE failure rules:
 *
 * - **Display** ([namesForDisplay], [observeNames]): lists, counts, search, tags, favourites. A failed read shows everything
 *   (hiding real recordings is worse than briefly showing a trashed one); logged. [com.baba.callvault.data.merge.HiddenMergeParts]
 *   already unions these names in, so every reader of it hides trashed calls too.
 * - **Act** ([snapshotOrNull]): anything that deletes, parks, forgets, stamps or re-creates a catalog row (retention's untracked
 *   sweep A3, the copy worker F7, the device-folder rescan F3, the sync sweep, the Drive seed and catch-up). A failed read returns
 *   null, which the caller MUST treat as UNKNOWN: it skips the act this run.
 *
 * A device with no transcripts.db has no trash: an empty set, and the database is not created by asking.
 */
object TrashedKeys {

    private const val TAG = "CV:TrashedKeys"

    /** The names an act must leave alone, and the document keys ([RecordingDeleter.keyOf]) of every copy the trash holds. */
    data class Snapshot(val names: Set<String>, val documentKeys: Set<String>, val emptied: Map<String, Long> = emptyMap()) {
        fun holdsName(name: String): Boolean = name in names

        /**
         * Review M6: [name] was emptied for good, and a document of it last changed at [modified] dates from before that (or its time
         * is unknown): it is that call's leftover, never a new call. See [TrashTombstones].
         */
        fun emptiedBefore(name: String, modified: Long): Boolean = emptied[name]?.let { modified <= 0L || modified <= it } == true

        fun holdsDocument(uri: Uri): Boolean = RecordingDeleter.keyOf(uri) in documentKeys

        companion object {
            val EMPTY = Snapshot(emptySet(), emptySet())
        }
    }

    /** For an ACT. Null = unreadable = UNKNOWN: do nothing this run. Every recording entry counts, hiding or not, in any state. */
    suspend fun snapshotOrNull(context: Context): Snapshot? = try {
        if (!TranscriptDatabase.exists(context)) {
            Snapshot(emptySet(), emptySet(), TrashTombstones.all(context))
        } else {
            val db = TranscriptDatabase.getOrNull(context) ?: return null
            val dao = db.trashDao()
            val entries = dao.all()
            val names = entries.filter { it.kind == com.baba.callvault.data.transcripts.db.TrashKind.RECORDING }.map { it.displayName }.toSet()
            val keys = dao.documentUris().map { RecordingDeleter.keyOf(Uri.parse(it)) }.toSet()
            Snapshot(names, keys, TrashTombstones.all(context))
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLogger.w(TAG, "Could not read the trash; acts that need it wait: ${e.javaClass.simpleName}")
        null
    }

    /** For DISPLAY: the names to hide now; empty (logged) when unreadable. */
    suspend fun namesForDisplay(context: Context): Set<String> = try {
        if (!TranscriptDatabase.exists(context)) emptySet()
        else TranscriptDatabase.getOrNull(context)?.trashDao()?.hiddenNames()?.toSet() ?: emptySet()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLogger.w(TAG, "Could not read the trash; showing everything: ${e.javaClass.simpleName}")
        emptySet()
    }

    /**
     * For DISPLAY, live. Never creates transcripts.db (LibraryCountsUntouchedDatabaseTest): with no database there is nothing to
     * hide on the pages that read it (no transcript, tag or favourite exists either), and the Home list hides a trashed call by its
     * dropped catalog row. A refused (newer) file shows everything.
     */
    fun observeNames(context: Context): Flow<Set<String>> {
        val db = runCatching { if (TranscriptDatabase.exists(context)) TranscriptDatabase.getOrNull(context) else null }.getOrNull()
            ?: return flowOf(emptySet())
        return db.trashDao().observeHiddenNames()
            .map { it.toSet() }
            .catch {
                AppLogger.w(TAG, "Could not watch the trash; showing everything: ${it.javaClass.simpleName}")
                emit(emptySet())
            }
    }
}
