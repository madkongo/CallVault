/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.ui.screens

/**
 * Reads the Compose source of `ui/` as text and says which string resources a settings row draws, so
 * [SettingsSearchIndexDriftTest] can hold the search index to it (BabApps N2-081). It replaces the Python script that
 * used to build the index by hand and drifted from it.
 *
 * It follows every composable the row calls (any capitalised name defined under ui/, and lower-case helpers defined in
 * the same file) down to [DEPTH_LIMIT] levels, collecting `R.string.<name>`. It FAILS CLOSED: a row function that is not
 * found, a function body that cannot be brace-matched on the way (even when another function of the same name reads fine), or a call still unfollowed at the depth limit throws (a broken lower-case helper of another file also throws although it would not be followed: a false failure, the safe direction),
 * so "no strings found" can never pass for a row.
 */
internal object SettingsSearchScan {

    /** Texts that sit on many rows and would match every search. */
    val GENERIC = setOf(
        "general_cancel", "general_ok", "general_close", "general_back", "general_recommended",
        "general_not_set", "settings_info_about", "settings_info_got_it",
    )

    const val DEPTH_LIMIT = 8

    class Def(val file: String, val body: String)

    class Source(val defs: Map<String, List<Def>>, val broken: Set<String>)

    private val FUN = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.<>?]+\.)?(\w+)\s*\(""")
    private val CALL = Regex("""\b([A-Za-z_]\w*)\s*[({]""")
    private val RES = Regex("""(?<!android\.)\bR\.string\.(\w+)""")
    private val DECL_START = Regex("""(?m)^[^\s})]""")

    /** Comments off, so a string named in a KDoc or a commented-out line is not counted. */
    fun strip(text: String): String =
        text.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("(?m)(^|\\s)//[^\\n]*"), "$1")

    private fun matchClose(s: String, from: Int, open: Char, close: Char): Int {
        var depth = 0
        for (j in from until s.length) {
            if (s[j] == open) depth++ else if (s[j] == close) {
                depth--
                if (depth == 0) return j
            }
        }
        return -1
    }

    /** Every function of [files] (path to text): its parameters and body, and the names whose body could not be read. */
    fun parse(files: Map<String, String>): Source {
        val defs = HashMap<String, MutableList<Def>>()
        val broken = HashSet<String>()
        for ((path, raw) in files) {
            val s = strip(raw)
            for (m in FUN.findAll(s)) {
                val name = m.groupValues[1]
                val p = m.range.last
                val pe = matchClose(s, p, '(', ')')
                var k = if (pe < 0) -1 else pe + 1
                while (k in 0 until s.length && s[k] != '{' && s[k] != '=') k++
                if (k < 0 || k >= s.length) { broken += name; continue }
                val body = if (s[k] == '{') {
                    val e = matchClose(s, k, '{', '}')
                    if (e < 0) { broken += name; continue }
                    s.substring(p, e + 1)
                } else {
                    val end = DECL_START.find(s, k)?.range?.first ?: s.length
                    s.substring(p, end)
                }
                defs.getOrPut(name) { mutableListOf() } += Def(path, body)
            }
        }
        return Source(defs, broken)
    }

    /** The string resource NAMES [root] draws, generic ones left out. Throws when the scan cannot be trusted. */
    fun stringsOf(source: Source, root: String): Set<String> {
        val start = source.defs[root]?.firstOrNull() ?: error("settings search scan: row function $root not found")
        val out = HashSet<String>()
        val unresolved = HashSet<String>()
        val seen = HashSet<Def>()
        fun resolve(name: String, file: String): List<Def> {
            val all = source.defs[name].orEmpty()
            return all.filter { it.file == file }.ifEmpty { all }
        }
        fun go(name: String, file: String, depth: Int) {
            for (d in resolve(name, file)) {
                if (!seen.add(d)) continue
                RES.findAll(d.body).forEach { out += it.groupValues[1] }
                for (c in CALL.findAll(d.body).map { it.groupValues[1] }.toSet()) {
                    if (c in source.broken) error("settings search scan: $root reaches $c, whose body cannot be read")
                    val defs = source.defs[c] ?: continue
                    if (!(c[0].isUpperCase() || defs.any { it.file == d.file })) continue
                    if (depth + 1 > DEPTH_LIMIT) unresolved += c else go(c, d.file, depth + 1)
                }
            }
        }
        go(root, start.file, 0)
        check(unresolved.isEmpty()) { "settings search scan: $root still has unfollowed calls at depth $DEPTH_LIMIT: $unresolved" }
        return out - GENERIC
    }
}
