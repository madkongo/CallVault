/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.merge

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import java.util.concurrent.ConcurrentHashMap

/**
 * BabApps #582 D15, the adoption guard's second layer for the two sites that create rows from a folder listing: the catalog seed and
 * the rescan add. A row for a hidden merge part (a manifest part with no row) would un-hide it, so a later delete of that row could take
 * the part's kept data, and a short file adopted as the part would lose the tail only the merged call still holds. Both callers hold
 * the delete lock, the one a merge or un-merge takes its claim in, so the answers cannot go stale before the write.
 */
internal object AdoptionGuard {

    /** Test seam for the world: the frame count of the audio at a URI, or null when it cannot be read. */
    internal var framesOf: (Context, Uri) -> Int? = { context, uri ->
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { MergeFormat.frameCount(it.fileDescriptor) }
        } catch (_: Exception) {
            null
        }
    }

    /** The names already told as not whole, so a rescan that meets the same file again writes no second line in this process. */
    private val toldIncomplete: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * D15 seed: [batch] without the hidden part names and the names a run holds (P; an unreadable P holds every name). A manifest that
     * cannot be read leaves the whole batch out: unknown means keep out, and the seed tries again on its own schedule.
     */
    suspend fun seedable(context: Context, batch: List<RecordingEntry>): List<RecordingEntry> {
        if (batch.isEmpty()) return batch
        val hidden = runCatchingSuspend { RecordingDatabase.get(context).mergePartDao().hiddenPartNames().toSet() }
            .onFailure { CallEndLog.record(context, SafeLine.of(UnMergeLines.ADOPTION_CHECK_FAILED, Arg.cls(it))) }
            .getOrNull() ?: return emptyList()
        val held = MergeGuard.heldPredicate(context)
        val keep = batch.filter { it.displayName !in hidden && !held(it.displayName) }
        val skipped = batch.size - keep.size
        if (skipped > 0) CallEndLog.record(context, SafeLine.of(UnMergeLines.SEED_SKIPPED_MERGE, Arg.count(skipped)))
        return keep
    }

    /**
     * F5 rescan add: true unless [name] is a hidden part whose file at [uri] is not the whole part (its frame count is not the manifest's).
     * A whole one is that call back and is adopted with its kept data. A partial one is told once per name per process.
     */
    suspend fun mayAddFound(context: Context, name: String, uri: Uri): Boolean {
        val expected = runCatchingSuspend { RecordingDatabase.get(context).mergePartDao().frameCountOfHiddenPart(name) }
            .getOrElse {
                CallEndLog.record(context, SafeLine.of(UnMergeLines.ADOPTION_CHECK_FAILED, Arg.cls(it)))
                return false
            } ?: return true
        if (framesOf(context, uri) == expected) return true
        if (toldIncomplete.add(name)) CallEndLog.record(context, SafeLine.of(UnMergeLines.RESCAN_HIDDEN_PART_INCOMPLETE))
        return false
    }

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        toldIncomplete.clear()
    }
}
