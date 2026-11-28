/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.annotation.SuppressLint
import android.content.Context

/**
 * The framework vocabulary the skeleton keeps (G12-B, design W3-G12 §3.9): `res/raw/framework_vocabulary.txt`, built by
 * `tools/vocab/build-vocab.py` from AOSP's own log literals and words seen in three or more people's reports, never by
 * hand. One word per line; `#` starts a comment.
 *
 * Looked up by name, not by `R.raw`: the file lands in its own commit after one human look at the admitted report words
 * (brief correction 5), and until then the build has none. With no vocabulary every word not in a template becomes
 * `<word>`, which is the safe direction, and the report says so. When the file lands, this switches to `R.raw` and the
 * resource is kept from shrinking.
 */
object FrameworkVocabulary {

    data class Loaded(val words: Set<String>, val bundled: Boolean)

    private const val NAME = "framework_vocabulary"

    @SuppressLint("DiscouragedApi")
    fun load(context: Context): Loaded = try {
        val id = context.resources.getIdentifier(NAME, "raw", context.packageName)
        if (id == 0) {
            Loaded(emptySet(), bundled = false)
        } else {
            context.resources.openRawResource(id).bufferedReader().useLines { lines -> Loaded(parse(lines), bundled = true) }
        }
    } catch (e: Exception) {
        com.baba.callvault.utils.AppLogger.w("CV:SystemLog", "Could not read the framework vocabulary: ${e.javaClass.simpleName}")
        Loaded(emptySet(), bundled = false)
    }

    /** Words of [lines]: trimmed, blank and `#` lines left out. */
    fun parse(lines: Sequence<String>): Set<String> =
        lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toSet()
}
