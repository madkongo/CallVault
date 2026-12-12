/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.guards.GuardKit
import java.io.File

/** G16-D wiring checks over production source: a function's block taken by brace matching (never a fixed window), comments out. */
internal object G16dSource {

    fun text(relative: String): String = File(GuardKit.mainRoot, relative).readText()

    /** The code (comments removed, strings kept) of the block that follows [marker] in [relative]. */
    fun body(relative: String, marker: String): String {
        val cleaned = GuardKit.clean(text(relative))
        val at = cleaned.masked.indexOf(marker)
        require(at >= 0) { "marker not found in $relative: $marker" }
        val open = cleaned.masked.indexOf('{', at)
        val close = GuardKit.matching(cleaned.masked, open)
        require(close > open) { "unbalanced braces after $marker in $relative" }
        return cleaned.code.substring(open, close + 1)
    }
}
