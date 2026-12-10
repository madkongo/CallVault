/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context

/**
 * Review M6 (#539): the names of calls the trash emptied for good, with when. An upload that landed while the trash could not be
 * read can leave a Drive document of a trashed call untracked; once the entry is emptied its name is free, and the catalog seed would
 * add that document back as a new call. The seed reads these marks ([TrashedKeys.Snapshot.emptiedBefore]) and leaves such a
 * document out: never deleted on this evidence (unknown means keep), only never listed again. A document changed after the empty
 * (a new call reusing the name) is not held back.
 *
 * Bounded: the newest [MAX] marks are kept. Written with commit() from the empty's IO thread, under the delete lock.
 */
internal object TrashTombstones {

    private const val PREFS = "trash_tombstones"
    private const val KEY = "emptied"
    private const val SEP = '|'
    internal const val MAX = 1_000

    /** Records [name] as emptied at [at]. Returns the failure, or null when it was written. */
    fun record(context: Context, name: String, at: Long): Throwable? = runCatching {
        val old = all(context)
        val now = old + (name to maxOf(at, old[name] ?: 0L))
        val kept = now.entries.sortedByDescending { it.value }.take(MAX).map { "${it.value}$SEP${it.key}" }.toSet()
        check(prefs(context).edit().putStringSet(KEY, kept).commit()) { "commit refused" }
    }.exceptionOrNull()

    /** Every mark, name to when it was emptied. A malformed line is skipped. Throws when the preferences cannot be read. */
    fun all(context: Context): Map<String, Long> =
        prefs(context).getStringSet(KEY, emptySet()).orEmpty().mapNotNull { line ->
            val at = line.substringBefore(SEP).toLongOrNull() ?: return@mapNotNull null
            val name = line.substringAfter(SEP, "").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            name to at
        }.groupBy({ it.first }, { it.second }).mapValues { (_, v) -> v.max() }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
