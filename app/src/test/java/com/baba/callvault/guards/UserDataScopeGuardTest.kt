/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #268 (G11-A r2, review L1): a user-data write (a note, a tag or mark, a text delete) is never launched in a composition's
 * `rememberCoroutineScope()`. Recreation cancels that scope in the same disposal that flushes the note, so the save never
 * ran and the last words were lost. Use [com.baba.callvault.data.UserWrites] (HomeUserWrites on the Home screen).
 * No baseline: the tree is clean.
 */
class UserDataScopeGuardTest {

    object Scanner {
        private val scopeVar = Regex("""\b(?:val|var)\s+(\w+)\s*=\s*rememberCoroutineScope\s*\(\s*\)""")
        private val userData = Regex(
            """\bsaveNote\s*\(|\bwriteNoteRow\s*\(|\bTagRepository\.(?:add|remove|rename|deleteEverywhere|dismissSuggestion)\s*\(|""" +
                """\bFlagRepository\.(?:add|remove)\s*\(|\bTranscriptRepository\.(?:delete|deleteSummary|deleteRows|deleteSummaryRows)\s*\(""",
        )

        fun scan(path: String, src: String): List<Hit> {
            if (!path.replace('\\', '/').startsWith("ui/")) return emptyList()
            val cl = GuardKit.clean(src)
            return scopeVar.findAll(cl.masked).flatMap { v ->
                GuardKit.lambdaBlocksAfter(cl.masked, Regex(Regex.escape(v.groupValues[1]) + """\.launch""")).mapNotNull { block ->
                    userData.find(cl.masked.substring(block.first, block.last + 1))?.let { cl.hit(block.first + it.range.first) }
                }
            }.distinctBy { it.line }.toList()
        }
    }

    @Test
    fun noUserDataWriteInACompositionScope() {
        val found = GuardKit.mainSources().flatMap { (p, s) -> Scanner.scan(p, s).map { "$p:${it.line}: ${it.text}" } }
        assertEquals("User-data writes launched in rememberCoroutineScope() (#268); use UserWrites:\n", emptyList<String>(), found)
    }

    @Test
    fun theOld268LinesTripIt() {
        val old = """
            fun Home() {
                val transcriptScope = rememberCoroutineScope()
                val save = { text: String -> transcriptScope.launch { RecordingExtrasRepository.saveNote(context, name, text) } }
                val tag = { transcriptScope.launch { TagRepository.add(context, name, "x") } }
                val share = { transcriptScope.launch { openShare() } }
            }
        """.trimIndent()
        assertEquals(2, Scanner.scan("ui/screens/HomeScreen.kt", old).size)
        assertEquals(0, Scanner.scan("data/Other.kt", old).size)
    }
}
