/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BabApps #526: a one-sided app recording is worded as what is known (the far side was not heard), with the other app
 * blocking capture as a possible cause and never as the fact. The user's line exists in every language the app ships, each
 * with its own "may" (the hedge word below), so a language cannot be left stating it as fact; the log line says it too.
 */
class OneSidedWordingTest {

    private val resRoot = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }

    /** Every language folder and the word that makes its line a possibility (not a fact). */
    private val hedge = mapOf(
        "values" to "may not allow",
        "values-ar" to "ربما",
        "values-b+zh+Hant" to "可能",
        "values-bn" to "নাও দিতে পারে",
        "values-de" to "möglicherweise",
        "values-el" to "ίσως",
        "values-es" to "puede que",
        "values-fa" to "ممکن است",
        "values-fr" to "peut-être",
        "values-hu" to "lehet, hogy",
        "values-it" to "potrebbe",
        "values-pl" to "może nie",
        "values-pt-rBR" to "pode não",
        "values-ru" to "возможно",
        "values-tr" to "olabilir",
        "values-uk" to "можливо",
        "values-vi" to "có thể",
        "values-zh-rCN" to "可能",
    )

    private fun oneSidedLine(folder: String): String? =
        Regex("""<string name="voip_one_sided_warning">(.*?)</string>""")
            .find(File(resRoot, "$folder/strings.xml").readText())?.groupValues?.get(1)

    @Test
    fun `every language folder the app ships has the line, and the test knows each one`() {
        val shipped = resRoot.listFiles { f -> f.isDirectory && f.name.startsWith("values") && File(f, "strings.xml").exists() }!!
            .map { it.name }.filter { oneSidedLine(it) != null }.toSet()
        assertEquals("a new language folder needs its hedge word in this test", hedge.keys, shipped)
    }

    @Test
    fun `no language states the other app's blocking as fact`() {
        hedge.forEach { (folder, word) ->
            val line = oneSidedLine(folder)!!
            assertTrue("$folder: no '$word' in: $line", line.contains(word))
        }
    }

    @Test
    fun `the default line also names the silent far side`() {
        val line = oneSidedLine("values")!!
        assertTrue("no silence case in: $line", line.contains("said nothing"))
        assertFalse("still says only your side was recorded: $line", line.contains("Only your side"))
    }

    private fun source(rel: String): String =
        listOf(File("src/main/java/com/baba/callvault/$rel"), File("app/src/main/java/com/baba/callvault/$rel")).first { it.isFile }.readText()

    @Test
    fun `the log lines say what was seen and offer the cause as a possibility`() {
        val coordinator = source("services/recording/VoipRecordingCoordinator.kt")
        assertFalse(coordinator.contains("captured only your side — the other app blocks capture"))
        assertTrue(coordinator.contains("captured only your side — the far side was never heard (the other app may block capture"))
        assertFalse(source("server/FarAudibilityLine.kt").contains("this app blocks capture, or"))
    }
}
