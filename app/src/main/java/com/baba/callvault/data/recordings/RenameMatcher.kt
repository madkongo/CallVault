/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.DeviceFolderRescan.Listed

/**
 * Which missing device copy is really a file that was renamed in the folder (C100).
 *
 * A file manager's rename looks, to a rescan, like a delete plus a new file, and forgetting the "deleted" row wipes
 * the call's transcript, note, star and tags. The old file is gone, so its bytes cannot be compared; what the catalog
 * remembered of it can: its size, its container and (loosely) its time and name. A pair is made only when it is the
 * ONLY plausible one, both ways. Anything doubtful is returned as [Result.ambiguous] and is neither renamed nor
 * forgotten: a call kept listed for one more refresh costs nothing, a note put on the wrong call or a transcript
 * thrown away cannot be undone.
 *
 * Pure, so every rule is tested.
 */
object RenameMatcher {

    /** A device copy the catalog holds that the folder no longer lists, as the catalog last knew it. */
    data class Gone(val displayName: String, val uri: String, val sizeBytes: Long?, val lastModified: Long)

    data class Rename(val from: Gone, val to: Listed)

    /** [renames] are safe to apply; [ambiguous] have a candidate but no unique one and must be left as they are. */
    data class Result(val renames: List<Rename>, val ambiguous: List<Gone>)

    /** Shortest name stem that may count as "the same name" when one contains the other. */
    private const val MIN_RELATED_STEM = 8

    fun pair(gone: List<Gone>, added: List<Listed>): Result {
        val picks = LinkedHashMap<Gone, List<Listed>>()
        for (g in gone) {
            val size = g.sizeBytes?.takeIf { it > 0L } ?: continue
            val candidates = added.filter { it.sizeBytes == size && extensionOf(it.name) == extensionOf(g.displayName) }
            if (candidates.isNotEmpty()) picks[g] = narrow(g, candidates)
        }
        // A new file wanted by two missing ones belongs to neither for certain.
        val wantedBy = picks.values.filter { it.size == 1 }.groupingBy { it.single() }.eachCount()
        val renames = mutableListOf<Rename>()
        val ambiguous = mutableListOf<Gone>()
        for ((g, chosen) in picks) {
            val only = chosen.singleOrNull()
            if (only != null && wantedBy[only] == 1) renames += Rename(g, only) else ambiguous += g
        }
        return Result(renames, ambiguous)
    }

    /** Several same-size candidates: the modification time (a rename keeps it), then the name, may single one out. */
    private fun narrow(g: Gone, candidates: List<Listed>): List<Listed> {
        if (candidates.size == 1) return candidates
        val sameTime = candidates.filter { g.lastModified > 0L && it.lastModified == g.lastModified }
        if (sameTime.size == 1) return sameTime
        val sameName = (sameTime.ifEmpty { candidates }).filter { stemsRelated(g.displayName, it.name) }
        return if (sameName.size == 1) sameName else candidates
    }

    private fun extensionOf(name: String): String = name.substringAfterLast('.', "").lowercase()

    private fun stemOf(name: String): String = name.substringBeforeLast('.', name).lowercase()

    private fun stemsRelated(a: String, b: String): Boolean {
        val x = stemOf(a)
        val y = stemOf(b)
        val (short, long) = if (x.length <= y.length) x to y else y to x
        return short.length >= MIN_RELATED_STEM && long.contains(short)
    }
}
