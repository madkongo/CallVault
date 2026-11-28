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
import org.junit.Test
import java.io.File

/**
 * G12-B (design W3-G12 §3.9, review R3-M1, security R3-4, R4): the framework vocabulary the skeleton keeps. No non-ASCII
 * token; no capitalised token that AOSP does not log capitalised; no capitalised form of a listed first name; lengths
 * 2-40; no token admitted from the reports of fewer than three people (the maintainer's phones are one person).
 *
 * The real `res/raw/framework_vocabulary.txt` and `tools/vocab/vocab-meta.tsv` landed after the coordinator's human look
 * (round 1b, no token refused); [eachRuleTrips] proves each rule trips on a crafted list.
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
        val words = FrameworkVocabulary.parse(vocabularyFile.readLines().asSequence())
        assertEquals(emptyList<String>(), problems(words, readMeta(metaFile), readNames(namesFile)))
    }

    /** Mechanical (coordinator, round 1b): the file is what the script makes from its tags, with the counts it printed. */
    @Test
    fun theBuildIsMechanical() {
        val header = metaFile.readLines().filter { it.startsWith("# ") }.associate { it.removePrefix("# ").substringBefore(':') to it.substringAfter(": ") }
        val tags = listOf("android-12.0.0_r1", "android-16.0.0_r4", "android-17.0.0_r1")
        assertEquals(tags.joinToString(" "), header["tags"])
        val script = File(repo, "tools/vocab/build-vocab.py").readText()
        assertTrue("the script's TAGS changed", script.contains("TAGS = [" + tags.joinToString(", ") { "\"$it\"" } + "]"))
        assertEquals("platform/frameworks/base platform/frameworks/av platform/system/core", header["repos"])
        val counts = header.getValue("counts").split(' ').associate { it.substringBefore('=') to it.substringAfter('=').toInt() }
        val meta = readMeta(metaFile)
        val words = FrameworkVocabulary.parse(vocabularyFile.readLines().asSequence())
        assertEquals(words, meta.keys)
        assertEquals(counts["size"], words.size)
        assertEquals(counts["aosp"], meta.values.count { it.source == "aosp" })
        assertEquals(counts["report"], meta.values.count { it.source == "report" })
        assertEquals(0, counts["refused"])
    }

    /** Round 1b: the build cut report lines with a Python copy of the redactor; no kept word may be one the real one changes. */
    @Test
    fun everyWordSurvivesTheRedactorUnchanged() {
        val words = FrameworkVocabulary.parse(vocabularyFile.readLines().asSequence())
        val changed = words.filter { w ->
            com.baba.callvault.utils.Redaction.clean(w, com.baba.callvault.utils.Redaction.Target.EXPORT, "0123456789abcdef") != w ||
                com.baba.callvault.utils.Redaction.clean("x $w y", com.baba.callvault.utils.Redaction.Target.EXPORT, "0123456789abcdef") != "x $w y"
        }
        assertEquals(emptyList<String>(), changed.sorted())
    }

    @Test
    fun theNamesListIsThere() {
        val names = readNames(namesFile)
        assertTrue("first-names list too small: ${names.size}", names.size > 5_000)
        assertTrue(listOf("Will", "Grace", "Dana", "Muhammad", "Sergey", "Noa").all { it in names })
    }

    @Test
    fun eachRuleTrips() {
        val names = setOf("Will", "Grace", "MEL")
        val meta = mapOf(
            "connected" to Meta("aosp", 0, false),
            "Will" to Meta("aosp", 0, true),
            "Started" to Meta("report", 5, false),
            "flaky" to Meta("report", 2, false),
            "שלום" to Meta("aosp", 0, false),
            "x" to Meta("aosp", 0, false),
            "MEL" to Meta("report", 5, false),
        )
        val found = problems(meta.keys, meta, names)
        assertEquals(6, found.size)
        assertTrue(found.toString(), found.any { it.startsWith("'MEL'") })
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
            capitalised && w in names && !(w.all { it.isUpperCase() } && m.source == "aosp") -> "'$w' is a capitalised first name"
            capitalised && !m.aospCapitalised -> "'$w' is capitalised but AOSP does not log it capitalised"
            m.source == "report" && m.people < 3 -> "'$w' was admitted from ${m.people} people's reports"
            else -> null
        }
    }

    private fun readMeta(f: File): Map<String, Meta> = f.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.drop(1).associate { line ->
        val (token, source, people, cap) = line.split('\t')
        token to Meta(source, people.toInt(), cap == "yes")
    }

    /** The Title-case and ALL-CAPS forms of every listed name, as the build removes them (round 2: `MEL`, `ISA` too). */
    private fun readNames(f: File): Set<String> = f.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        .flatMap { listOf(it.lowercase().replaceFirstChar { c -> c.uppercase() }, it.uppercase()) }.toSet()
}
