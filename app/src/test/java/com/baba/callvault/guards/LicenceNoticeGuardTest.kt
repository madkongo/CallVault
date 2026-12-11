package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G-12 (BabApps #402): every component NOTICE.md lists as bundled (a `- Name — Copyright ...` line under a `## Bundled`
 * heading) has a json in aboutLibrariesConfig/libraries/ with a licence id, so the in-app licence screen names it too.
 * The GPLv3 section 7 attribution strings stay pinned by their own tests.
 */
class LicenceNoticeGuardTest {

    private val repo: File = GuardKit.moduleDir.canonicalFile.parentFile
    private val libraries = File(repo, "aboutLibrariesConfig/libraries")

    /** Component names in the `## Bundled` sections of [notice]. */
    fun bundledComponents(notice: String): List<String> {
        val out = mutableListOf<String>()
        var inBundled = false
        for (line in notice.lines()) {
            if (line.startsWith("## ")) inBundled = line.startsWith("## Bundled")
            else if (inBundled && line.startsWith("- ") && line.contains("Copyright")) out += line.removePrefix("- ").substringBefore(" — ").trim()
        }
        return out
    }

    private fun jsonName(f: File) = Regex(""""name"\s*:\s*"([^"]+)"""").findAll(f.readText()).lastOrNull()?.groupValues?.get(1).orEmpty()

    @Test
    fun everyBundledComponentHasALicenceEntry() {
        val components = bundledComponents(File(repo, "NOTICE.md").readText())
        assertTrue("NOTICE.md should list the bundled components: $components", components.size >= 4)
        val entries = libraries.listFiles { f -> f.extension == "json" }.orEmpty().associateBy { jsonName(it).lowercase() }
        components.forEach { c ->
            val entry = entries[c.lowercase()]
            assertTrue("NOTICE.md lists '$c' as bundled but aboutLibrariesConfig/libraries has no json named '$c'", entry != null)
            val licences = Regex(""""licenses"\s*:\s*\[\s*"([^"]+)"""").find(entry!!.readText())?.groupValues?.get(1)
            assertTrue("${entry.name} has no licence id", !licences.isNullOrBlank())
        }
    }

    @Test
    fun theFourComponentsThatWereMissingAreListed() {
        val names = bundledComponents(File(repo, "NOTICE.md").readText()).map { it.lowercase() }
        listOf("whisper.cpp", "llama.cpp", "silero vad", "opencc").forEach { assertTrue("$it missing from NOTICE.md", it in names) }
    }

    @Test
    fun theParserReadsOnlyBundledSections() {
        val notice = "## Bundled code\n- A — Copyright x — MIT\n- note without the word\n## Downloaded\n- B — Copyright y — MIT\n"
        assertEquals(listOf("A"), bundledComponents(notice))
    }
}
