/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RemovalLines

/** Which recordings a removal line is about (BabApps #701): the date and time of the first [MAX], then "+n more". Never a name or a number. */
internal object RemovedStamps {
    const val MAX = 5

    fun of(names: Collection<String>): SafeLine {
        if (names.isEmpty()) return SafeLine.of(RemovalLines.NAMES_NONE)
        val more = names.size - MAX
        val stamps = names.take(MAX).map { Arg.recording(it, stampOnly = true) }
        return SafeLine.of(RemovalLines.NAMES, Arg.list(if (more > 0) stamps + Arg.line(SafeLine.of(RemovalLines.NAMES_MORE, Arg.count(more))) else stamps, ListSep.COMMA))
    }
}
