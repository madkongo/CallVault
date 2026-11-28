/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.guards.GuardKit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * G12-B (design W3-G12 §3.9, review R3-M1, security R3-4, R4): the framework vocabulary the skeleton keeps. No non-ASCII
 * token; no capitalised token that AOSP does not log capitalised; no capitalised form of a listed first name; lengths
 * 2-40; no token admitted from the reports of fewer than three people (the maintainer's phones are one person).
 *
 * The real `res/raw/framework_vocabulary.txt` and its `tools/vocab/vocab-meta.tsv` land after the coordinator's human look
 * (brief correction 5); until then [theBundledVocabularyIsClean] is skipped and [eachRuleTrips] proves the rules.
 */
class VocabularyCleanTest {

    private val repo = GuardKit.moduleDir.canonicalFile.parentFile
    private val vocabularyFile = File(GuardKit.moduleDir, "src/main/res/raw/framework_vocabulary.txt")
    private val metaFile = File(repo, "tools/vocab/vocab-meta.tsv")
    private val namesFile = File(repo, "tools/vocab/first-names.txt")

    /** One row of the build's meta file. */
    data class Meta(val source: String, val people: Int, val aospCapitalised: Boolean)

    @Test
    fun theBundledVocabularyIsClean() {
        assumeTrue("the vocabulary has not landed yet", vocabularyFile.isFile && metaFile.isFile)
        val words = FrameworkVocabulary.parse(vocabularyFile.readLines().asSequence())
        assertEquals(emptyList<String>(), problems(words, readMeta(metaFile), readNames(namesFile)))
    }

    @Test
    fun theNamesListIsThere() {
        val names = readNames(namesFile)
        assertTrue("first-names list too small: ${names.size}", names.size > 5_000)
        assertTrue(listOf("Will", "Grace", "Dana", "Muhammad", "Sergey", "Noa").all { it in names })
    }

    @Test
    fun eachRuleTrips() {
        val names = setOf("Will", "Grace")
        val meta = mapOf(
            "connected" to Meta("aosp", 0, false),
            "Will" to Meta("aosp", 0, true),
            "Started" to Meta("report", 5, false),
            "flaky" to Meta("report", 2, false),
            "שלום" to Meta("aosp", 0, false),
            "x" to Meta("aosp", 0, false),
        )
        val found = problems(meta.keys, meta, names)
        assertEquals(5, found.size)
        assertTrue(found.toString(), found.any { it.startsWith("'Will'") })
        assertTrue(found.toString(), found.any { it.startsWith("'Started'") })
        assertTrue(found.toString(), found.any { it.startsWith("'flaky'") })
        assertTrue(found.toString(), found.any { it.startsWith("'שלום'") })
        assertTrue(found.toString(), found.any { it.startsWith("'x'") })
        assertEquals(emptyList<String>(), problems(setOf("connected"), meta, names))
    }

    private fun problems(words: Set<String>, meta: Map<String, Meta>, names: Set<String>): List<String> = words.mapNotNull { w ->
        val m = meta[w]
        val capitalised = w.first().isUpperCase()
        when {
            m == null -> "'$w' has no row in the build's meta file"
            !w.all { it.code < 128 } -> "'$w' is not ASCII"
            w.length !in 2..40 -> "'$w' is shorter than 2 or longer than 40"
            capitalised && w in names -> "'$w' is a capitalised first name"
            capitalised && !m.aospCapitalised -> "'$w' is capitalised but AOSP does not log it capitalised"
            m.source == "report" && m.people < 3 -> "'$w' was admitted from ${m.people} people's reports"
            else -> null
        }
    }

    private fun readMeta(f: File): Map<String, Meta> = f.readLines().drop(1).filter { it.isNotBlank() }.associate { line ->
        val (token, source, people, cap) = line.split('\t')
        token to Meta(source, people.toInt(), cap == "yes")
    }

    /** The Title-case form of every listed name, as the build removes them (revision 5: capitalised forms only). */
    private fun readNames(f: File): Set<String> = f.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        .map { it.lowercase().replaceFirstChar { c -> c.uppercase() } }.toSet()
}
