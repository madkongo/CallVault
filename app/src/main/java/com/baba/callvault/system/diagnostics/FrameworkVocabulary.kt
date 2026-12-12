/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.content.Context
import com.baba.callvault.R

/**
 * The framework vocabulary the skeleton keeps (G12-B, design W3-G12 §3.9): `res/raw/framework_vocabulary.txt`, built by
 * `tools/vocab/build-vocab.py` from AOSP's own log literals and words seen in three or more people's reports, never by
 * hand (its inputs and counts are in `tools/vocab/vocab-meta.tsv`, checked by VocabularyCleanTest). One word per line;
 * `#` starts a comment. Referenced through `R.raw`, so resource shrinking keeps it. A read that fails leaves no
 * vocabulary: every word outside a template becomes `<word>`, the safe direction, and the report says so.
 */
object FrameworkVocabulary {

    data class Loaded(val words: Set<String>, val bundled: Boolean)

    fun load(context: Context): Loaded = try {
        context.resources.openRawResource(R.raw.framework_vocabulary).bufferedReader().useLines { lines -> Loaded(parse(lines), bundled = true) }
    } catch (e: Exception) {
        com.baba.callvault.utils.AppLogger.w("CV:SystemLog", "Could not read the framework vocabulary: ${e.javaClass.simpleName}")
        Loaded(emptySet(), bundled = false)
    }

    /** Words of [lines]: trimmed, blank and `#` lines left out. */
    fun parse(lines: Sequence<String>): Set<String> =
        lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toSet()
}
