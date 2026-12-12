package com.baba.callvault.utils.safelog

import com.baba.callvault.guards.GuardKit
import com.baba.callvault.utils.safelog.templates.WriterLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * G12-B2 F0a (BabApps #484, design W3-G12B2 §1.2 Vocabulary, security M4, R2-M2, R2-L3/L4, §10 "a vocabulary hash
 * mismatch", "the names filter"): the safe-log vocabulary is the framework vocabulary minus the given-names, surnames
 * and relationship lists (case-insensitively), its hash is checked, and it installs once. Leak samples: Dana, Cohen.
 */
class VocabularyTest {

    private val repo = GuardKit.moduleDir.canonicalFile.parentFile
    private val asset = File(GuardKit.moduleDir, "src/main/assets/safelog_vocabulary.txt")
    private val framework = File(GuardKit.moduleDir, "src/main/res/raw/framework_vocabulary.txt")

    @After
    fun tearDown() = Vocabulary.resetForTest()

    private fun folded(name: String) = File(repo, "tools/vocab/$name").readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.trim().lowercase() }.toSet()

    private fun words(f: File) = f.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

    @Test
    fun theAssetIsTheFrameworkVocabularyMinusEveryListedNameCaseInsensitively() {
        val removed = folded("first-names.txt") + folded("surnames.txt") + folded("surnames-world.txt") + folded("relations.txt")
        val want = words(framework).filter { it.lowercase() !in removed }.sorted()
        assertEquals(want, words(asset))
        val kept = words(asset)
        assertEquals(emptyList<String>(), kept.filter { it.lowercase() in removed })
        listOf("Will", "will", "Mark", "mark", "Grace", "Baker", "Brown", "Bank", "Home", "Mom", "Dana", "Cohen",
            // F0a r2: the words the reviews found surviving, and Census top-1,000 surnames.
            "Field", "field", "Major", "major", "Marshal", "park", "Park", "dr", "Dr", "Johnson", "Garcia", "Nguyen",
            // F0b: the Indian, Israeli (Latin script) and Latin-American surname lists; each of these is also a framework word.
            "Top", "top", "goes", "cue").forEach { assertFalse(it, it in kept) }
        assertTrue("the vocabulary lost its framework words", kept.size > 9_000 && "connected" in kept)
    }

    @Test
    fun theListsAreThere() {
        assertTrue(folded("first-names.txt").size > 5_000)
        assertTrue(listOf("baker", "cook", "brown", "hunter", "green", "taylor").all { it in folded("surnames.txt") })
        assertTrue("the Census top-1,000 surnames are missing", folded("surnames.txt").size > 1_000)
        // F0b: the Indian, Hebrew/Yiddish/Arabic and Spanish/Portuguese surname lists, fetched from Wikipedia by build-vocab.py.
        assertTrue("the world surnames list is missing", folded("surnames-world.txt").size > 3_000)
        assertTrue(listOf("sharma", "kumar", "gupta", "mizrahi", "silva", "santos").all { it in folded("surnames-world.txt") })
        assertTrue("the script does not read the world list", File(repo, "tools/vocab/build-vocab.py").readText().contains("\"surnames-world.txt\""))
        assertTrue(listOf("mom", "dad", "mum", "boss", "doctor", "bank", "home", "work", "wife", "husband").all { it in folded("relations.txt") })
    }

    @Test
    fun theHashConstantIsTheAssetsHash() {
        val hex = MessageDigest.getInstance("SHA-256").digest(asset.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals(hex, VocabularyHash.SHA256)
        val script = File(repo, "tools/vocab/build-vocab.py").readText()
        assertTrue("the script no longer writes the hash", script.contains("VocabularyHash") && script.contains("def safelog("))
    }

    @Test
    fun theRealAssetLoadsAndInstallsOnce() {
        val v = Vocabulary.fromAsset(asset.readBytes())
        assertTrue(v.bundled)
        assertEquals(words(asset).size, v.size)
        assertNull(Vocabulary.takeProblem())
        assertTrue(Vocabulary.install(v))
        assertFalse("a second install must not replace the first", Vocabulary.install(Vocabulary.EMPTY))
        assertSame(v, Vocabulary.installed())
        assertEquals("framework vocabulary install refused: one is already installed", Vocabulary.takeProblem()?.render())
        assertNull("said once", Vocabulary.takeProblem())
    }

    @Test
    fun aHashMismatchGivesTheEmptyVocabularyAndIsSaidOnce() {
        val tampered = asset.readBytes() + "Dana\nCohen\n".toByteArray()
        val v = Vocabulary.fromAsset(tampered)
        assertSame(Vocabulary.EMPTY, v)
        assertFalse(v.bundled)
        val problem = Vocabulary.takeProblem()
        assertSame(WriterLines.VOCABULARY_HASH_MISMATCH, problem?.template)
        assertEquals(
            "framework vocabulary not used: its hash does not match this build (${tampered.size} bytes); skeletons print placeholders only",
            problem?.render(),
        )
        assertNull(Vocabulary.takeProblem())
        assertTrue(Vocabulary.install(v))
        assertEquals("<word> <word>", Arg.skeleton("connected Dana").render())
    }

    @Test
    fun withTheRealVocabularyASkeletonKeepsFrameworkWordsOnly() {
        assertTrue(Vocabulary.install(Vocabulary.fromAsset(asset.readBytes())))
        val s = Arg.skeleton("connected to Mark Baker home will retry").render()
        assertTrue(s, s.startsWith("connected to <word> <word> <word> <word>"))
        assertFalse(s, s.contains("Mark") || s.contains("Baker") || s.contains("home") || s.contains("will"))
    }
}
