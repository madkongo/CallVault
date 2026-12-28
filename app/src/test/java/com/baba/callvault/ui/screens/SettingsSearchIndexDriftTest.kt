/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.ui.screens

import com.baba.callvault.R
import com.baba.callvault.utils.FILE_NAME_TEMPLATE_PRESETS
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * N2-081: the search index is held to the Compose source. A row's index strings must be exactly the strings its
 * code draws (the scan in [SettingsSearchScan]), apart from the few built outside ui/ ([EXTRAS]).
 */
class SettingsSearchIndexDriftTest {

    /** The mode row is drawn outside the groups (ScopedSettingsContent) by this function. */
    @Test fun noMergeSwitch() {
        org.junit.Assert.assertFalse(SettingsSearchIndex.rows.containsKey("MergeSubSection"))
        org.junit.Assert.assertFalse(allRows().contains("MergeSubSection"))
    }

    private val rowFunctions = mapOf(SettingsSearchIndex.MODE_ROW to "PrivilegedModeSubSection")

    /** Strings the scan cannot see because they are built outside ui/ (file-name presets, utils/FileNameTemplates.kt). */
    private val extras: Map<String, Set<Int>> = mapOf(
        "FileNameTemplateRow" to FILE_NAME_TEMPLATE_PRESETS.map { it.labelRes }.toSet(),
    )

    private val namesById: Map<Int, String> =
        R.string::class.java.fields.filter { it.type == Int::class.javaPrimitiveType }.associate { it.getInt(null) to it.name }

    private fun sourceFiles(): Map<String, String> {
        val root = listOf(File("src/main/java/com/baba/callvault/ui"), File("app/src/main/java/com/baba/callvault/ui"))
            .first { it.isDirectory }
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.associate { it.path to it.readText() }
    }

    private fun allRows(): List<String> =
        SettingsGroup.entries.flatMap { SettingsGroups.rowsOf(it) }.distinct() + SettingsSearchIndex.MODE_ROW

    @Test
    fun `every row's index strings equal the strings its code draws`() {
        val source = SettingsSearchScan.parse(sourceFiles())
        val problems = mutableListOf<String>()
        for (row in allRows()) {
            val entry = SettingsSearchIndex.rows[row]
            if (entry == null) {
                problems += "$row: no index entry"
                continue
            }
            val scanned = SettingsSearchScan.stringsOf(source, rowFunctions[row] ?: row)
            val extraNames = extras[row].orEmpty().mapNotNull { namesById[it] }.toSet()
            val indexed = entry.strings.map { namesById.getValue(it) }.toSet() - extraNames
            val expected = scanned - extraNames
            if (indexed != expected) {
                problems += "$row: missing from the index ${(expected - indexed).sorted()}, not drawn by the row ${(indexed - expected).sorted()}"
            }
        }
        assertEquals("the search index drifted from the settings code", emptyList<String>(), problems)
    }

    @Test
    fun `no row is without a way to find it`() {
        val empty = allRows().filter { r -> SettingsSearchIndex.rows[r]?.let { it.strings.isEmpty() && it.words.isEmpty() } ?: true }
        assertEquals(emptyList<String>(), empty)
    }

    @Test
    fun `the scan fails closed when a row function cannot be found`() {
        val source = SettingsSearchScan.parse(mapOf("A.kt" to "fun Other() { x(R.string.a_b) }"))
        try {
            SettingsSearchScan.stringsOf(source, "RenamedRow")
            fail("a missing row function must not scan as an empty row")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("RenamedRow"))
        }
    }

    @Test
    fun `the scan fails closed when a reached function cannot be brace matched`() {
        val source = SettingsSearchScan.parse(mapOf("A.kt" to "fun Row() { Broken() }\nfun Broken() { Text(R.string.x"))
        try {
            SettingsSearchScan.stringsOf(source, "Row")
            fail("an unreadable callee must not be skipped")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Broken"))
        }
    }

    @Test
    fun `the scan fails closed when a reached name has one readable and one unreadable definition`() {
        val source = SettingsSearchScan.parse(
            mapOf(
                "A.kt" to "fun Row() { Dup() }\nfun Dup() { Text(R.string.readable) }",
                "B.kt" to "fun Dup(x: Int) { Text(R.string.hidden",
            ),
        )
        try {
            SettingsSearchScan.stringsOf(source, "Row")
            fail("an unreadable overload must not be skipped because another one parsed")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Dup"))
        }
    }

    @Test
    fun `the scan fails closed at the depth limit with calls left`() {
        val chain = (0..SettingsSearchScan.DEPTH_LIMIT + 1).joinToString("\n") { "fun F$it() { F${it + 1}() }" } +
            "\nfun F${SettingsSearchScan.DEPTH_LIMIT + 2}() { Text(R.string.deep) }"
        val source = SettingsSearchScan.parse(mapOf("A.kt" to chain))
        try {
            SettingsSearchScan.stringsOf(source, "F0")
            fail("an unfinished chain must not pass")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("depth"))
        }
    }

    @Test
    fun `the scan follows callees across files, drops generic texts and comments`() {
        val source = SettingsSearchScan.parse(
            mapOf(
                "A.kt" to "fun Row() { Helper(); x(R.string.own); x(R.string.general_cancel) } // R.string.in_comment",
                "B.kt" to "fun Helper() = Text(R.string.helper_text)\nfun Other() { x(R.string.unrelated) }",
            ),
        )
        assertEquals(setOf("own", "helper_text"), SettingsSearchScan.stringsOf(source, "Row"))
    }

    @Test
    fun `the mode row is searchable by its own words`() {
        val entry = SettingsSearchIndex.rows.getValue(SettingsSearchIndex.MODE_ROW)
        listOf("shizuku", "sui", "standalone", "built-in", "mode").forEach { assertTrue(it in entry.words) }
    }
}
