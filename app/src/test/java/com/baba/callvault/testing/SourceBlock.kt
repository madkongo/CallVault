/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.testing

import com.baba.callvault.guards.GuardKit
import java.io.File

/**
 * Production source read as text, one block at a time by BRACE MATCHING (FIXER-RULES 2026-11-28: never a fixed window). The
 * marker is searched with comments and strings blanked, so a comment that names it never matches.
 */
internal object SourceBlock {

    /** The text of main source [relativePath] (relative to the callvault package), comments kept. */
    fun file(relativePath: String): String = File(GuardKit.mainRoot, relativePath).readText()

    /** The code (comments blanked) of the first `{ ... }` block that follows [marker] in [relativePath]. */
    fun after(relativePath: String, marker: Regex): String = after(file(relativePath), marker, relativePath)

    fun after(source: String, marker: Regex, what: String = "source"): String {
        val cleaned = GuardKit.clean(source)
        val hit = marker.find(cleaned.masked)?.range ?: throw AssertionError("no '$marker' in $what")
        val m = cleaned.masked
        // A marker ending in `(` (a declaration or a call): its arguments are skipped, so a default `= {}` is never taken for
        // the body. A marker holding a `{` (a `let {`): that brace is the block.
        val open = when {
            m[hit.last] == '(' -> GuardKit.matching(m, hit.last).let { close -> if (close < 0) -1 else m.indexOf('{', close) }
            m.substring(hit.first, hit.last + 1).contains('{') -> m.lastIndexOf('{', hit.last)
            else -> m.indexOf('{', hit.last)
        }
        if (open < 0) throw AssertionError("no block after '$marker' in $what")
        val close = GuardKit.matching(m, open)
        if (close < 0) throw AssertionError("unbalanced block after '$marker' in $what")
        return cleaned.code.substring(open, close + 1)
    }
}
