/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/**
 * The reason of a data-guard line (BabApps #484 F-end): the guard's reasons are this package's own fixed sentences, each a word here, plus
 * the simple name of a failure (`SQLiteException`) where a step threw. Only a name that is not a listed sentence is shaped as text; that
 * is the one skeleton call of the package's reasons (a failure class name the platform chose, so foreign:exception-class-name).
 */
internal object DataReasonArg {

    private const val JOURNAL_LEAD = "unreadable journal, "

    private val words: Map<String, LibraryLines> = LibraryLines.entries.filter { it.name.startsWith("DR_") && "{}" !in it.text }
        .associateBy { it.text }

    fun of(reason: String): Arg {
        words[reason]?.let { return Arg.line(SafeLine.of(it)) }
        if (reason.startsWith(JOURNAL_LEAD)) return Arg.line(SafeLine.of(LibraryLines.DR_JOURNAL_WITH, of(reason.removePrefix(JOURNAL_LEAD))))
        return Arg.skeleton(reason)
    }

    /** One of the guard's fixed words by its template (a constant at a call site, not a reason read from a variable). */
    fun word(template: LibraryLines): Arg = Arg.line(SafeLine.of(template))
}
