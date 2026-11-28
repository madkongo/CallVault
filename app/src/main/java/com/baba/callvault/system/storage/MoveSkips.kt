/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.utils.runCatchingSuspend

/**
 * After-call work still queued for a name (G16 §4.3 M2, r3 N5): a name it returns keeps its device copy (T4 skips it), because the work
 * reads the device file. G10 binds the real, durable source ([AfterCallPendingSeam.binding]); until then G16-C ships the safe default.
 * Null means unknown: every name is skipped.
 */
fun interface AfterCallPending {
    suspend fun names(context: Context, rows: List<RecordingEntry>, now: Long): Set<String>?

    /**
     * Asked again for one name right before its device copy is deleted (G10-F r2, G-M3), because the run's list is read once and a
     * proof can take minutes: true means pending now OR unknown, so this run keeps it. The default answers no: a binding with no
     * live source (G16-C's 7-day [AfterCallPendingSeam.DEFAULT]) has nothing newer to say than its answer at load.
     */
    suspend fun pendingNow(context: Context, name: String, now: Long): Boolean = false
}

object AfterCallPendingSeam {
    /** The default's window: every row from the last 7 days counts as pending (a row with no known time counts too). */
    const val DEFAULT_WINDOW_MS = 7L * 24 * 60 * 60_000L

    val DEFAULT = AfterCallPending { _, rows, now ->
        rows.filter { it.lastModified <= 0L || now - it.lastModified < DEFAULT_WINDOW_MS }.mapTo(HashSet()) { it.displayName }
    }

    /** G10 binds its implementation here when it merges (a BabApps hand-off); G16-C does not depend on G10. */
    @Volatile var binding: AfterCallPending = DEFAULT
}

/**
 * The names T4 never touches beyond the per-file rules (G16 §4.3, M2), read ONCE per run: G02-E's superseded and pending originals,
 * names with after-call work queued ([AfterCallPending]), and rows from the last 7 days without a cached waveform. Any part that
 * cannot be read makes [skips] true for every name (unknown keeps everything).
 */
internal class MoveSkips private constructor(private val names: Set<String>?) {
    fun skips(name: String): Boolean = names == null || name in names

    companion object {
        private const val CHUNK = 500

        suspend fun load(context: Context, rows: List<RecordingEntry>, now: Long): MoveSkips {
            val repair = RecordingDatabase.get(context).repairDao()
            val superseded = runCatchingSuspend { repair.supersededNames() }.getOrNull() ?: return MoveSkips(null)
            val pending = runCatchingSuspend { repair.allPending().map { it.originalName } }.getOrNull() ?: return MoveSkips(null)
            val afterCall = runCatchingSuspend { AfterCallPendingSeam.binding.names(context, rows, now) }.getOrNull() ?: return MoveSkips(null)
            val recent = rows.filter { it.lastModified <= 0L || now - it.lastModified < AfterCallPendingSeam.DEFAULT_WINDOW_MS }.map { it.displayName }
            val withShape = runCatchingSuspend {
                val dao = TranscriptDatabase.get(context).noteDao()
                recent.chunked(CHUNK).flatMap { dao.waveformNames(it) }.toSet()
            }.getOrNull() ?: return MoveSkips(null)
            return MoveSkips(superseded.toSet() + pending + afterCall + (recent - withShape))
        }

        internal fun of(names: Set<String>?) = MoveSkips(names)

        /** The rows whose sighting a listing changes, as two name lists: set (equal, none yet) and clear (absent or unequal). */
        fun sightings(rows: Collection<RecordingEntry>, listed: Map<String, Long>, sizeOf: (RecordingEntry) -> Long?): Pair<List<String>, List<String>> {
            val set = ArrayList<String>()
            val clear = ArrayList<String>()
            for (r in rows) {
                val size = sizeOf(r)
                val equal = size != null && size > 0L && listed[r.displayName] == size
                if (equal && r.driveSeenEqualAt == null) set += r.displayName
                if (!equal && r.driveSeenEqualAt != null) clear += r.displayName
            }
            return set to clear
        }
    }
}

/** Writes sightings in chunks (G16 §4.3): set where none yet, clear where one was. Never throws. */
internal suspend fun RecordingCatalog.updateSightings(context: Context, set: List<String>, clear: List<String>, now: Long) {
    runCatchingSuspend {
        val dao = RecordingDatabase.get(context).recordingDao()
        set.chunked(500).forEach { dao.setSeenEqualIfNull(it, now) }
        clear.chunked(500).forEach { dao.clearSeenEqual(it) }
    }
}
