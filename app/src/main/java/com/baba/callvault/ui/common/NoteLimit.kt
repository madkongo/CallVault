/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

/**
 * The length limit of a note (#688): new input stops at [MAX_CHARS].
 *
 * Only NEW input is refused. A note already longer (written before the limit, or joined by a merge) is shown and kept
 * whole: deleting from it works, adding to it does not. A paste is cut to what still fits, so the counter at the limit
 * explains why the end is missing. Counted in UTF-16 chars, the same unit [NoteCounter] shows.
 */
object NoteLimit {
    const val MAX_CHARS = 500

    /** What the field takes when it held [old] and the keyboard offers [new]. */
    fun accept(old: String, new: String): String {
        if (new.length <= MAX_CHARS || new.length <= old.length) return new
        val prefix = commonPrefix(old, new)
        val suffix = commonSuffix(old, new, prefix)
        val inserted = new.substring(prefix, new.length - suffix)
        // A note already over the limit may not grow, but a replaced selection may take back as many chars as it held.
        val cap = maxOf(MAX_CHARS, old.length)
        var room = (cap - prefix - suffix).coerceIn(0, inserted.length)
        // Never leave half of a surrogate pair (an emoji) at the cut.
        if (room in 1 until inserted.length && Character.isHighSurrogate(inserted[room - 1])) room--
        return new.substring(0, prefix) + inserted.substring(0, room) + new.substring(new.length - suffix)
    }

    private fun commonPrefix(a: String, b: String): Int {
        val max = minOf(a.length, b.length)
        var i = 0
        while (i < max && a[i] == b[i]) i++
        // Do not split a surrogate pair between the kept prefix and the inserted part.
        if (i in 1 until max && Character.isHighSurrogate(a[i - 1])) i--
        return i
    }

    /** The common suffix, never overlapping the first [prefix] chars of either string. */
    private fun commonSuffix(a: String, b: String, prefix: Int): Int {
        val max = minOf(a.length, b.length) - prefix
        var i = 0
        while (i < max && a[a.length - 1 - i] == b[b.length - 1 - i]) i++
        if (i in 1 until max && Character.isLowSurrogate(b[b.length - i])) i--
        return i
    }
}
