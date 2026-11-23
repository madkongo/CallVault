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
 * A file manager's rename looks, to a rescan, like a delete plus a new file. The old file is gone, so its bytes cannot
 * be read; the catalog remembers its [FileFingerprint] (size, modification time, hash of the first and last 64 KB), taken
 * while it was there. A pair is made only when that fingerprint matches a new file and no other new file matches it,
 * both ways. No fingerprint on either side means no pair, never a guess from the size. Two identical candidates are
 * returned as [Result.ambiguous] and are neither renamed nor forgotten.
 *
 * Pure, so every rule is tested.
 */
object RenameMatcher {

    /** A device copy the catalog holds that the folder no longer lists, as the catalog last knew it. */
    data class Gone(
        val displayName: String,
        val uri: String,
        val sizeBytes: Long?,
        val lastModified: Long,
        val fingerprint: FileFingerprint?,
    )

    data class Rename(val from: Gone, val to: Listed)

    /** [renames] are safe to apply; [ambiguous] have a candidate but no unique one and must be left as they are. */
    data class Result(val renames: List<Rename>, val ambiguous: List<Gone>)

    fun pair(gone: List<Gone>, added: List<Listed>, fingerprintOf: (Listed) -> FileFingerprint?): Result {
        val prints = HashMap<String, FileFingerprint?>()
        fun printOf(file: Listed): FileFingerprint? = prints.getOrPut(file.uri) { fingerprintOf(file) }

        val hits = LinkedHashMap<Gone, List<Listed>>()
        for (g in gone) {
            val old = g.fingerprint ?: continue
            val size = g.sizeBytes?.takeIf { it > 0L } ?: continue
            val sameSize = added.filter { it.sizeBytes == size && extensionOf(it.name) == extensionOf(g.displayName) }
            val same = sameSize.filter { file -> printOf(file)?.let { FileFingerprint.isSameFile(old, it) } == true }
            if (same.isNotEmpty()) hits[g] = same
        }
        // A new file that two missing ones both match belongs to neither for certain.
        val wantedBy = hits.values.filter { it.size == 1 }.groupingBy { it.single() }.eachCount()
        val renames = mutableListOf<Rename>()
        val ambiguous = mutableListOf<Gone>()
        for ((g, matched) in hits) {
            val only = matched.singleOrNull()
            if (only != null && wantedBy[only] == 1) renames += Rename(g, only) else ambiguous += g
        }
        return Result(renames, ambiguous)
    }

    private fun extensionOf(name: String): String = name.substringAfterLast('.', "").lowercase()
}
