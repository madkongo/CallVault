/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BabApps #560 T12: the `{source}` tag is offered in Settings with its description, it is accepted in a custom template, the
 * preview shows a phone call's `Phone`, and both new texts exist in every language the app ships.
 */
class SourceTagStringsTest {

    private val res: File = listOf("src/main/res", "app/src/main/res").map { File(it) }.first { it.isDirectory }

    @Test
    fun `the source tag is offered, accepted, and previewed as a phone call`() {
        val tag = RecordingFileNameFormatter.FileNamePlaceholder.entries.single { it.tag == "{source}" }
        assertEquals(com.baba.callvault.R.string.placeholder_source_desc, tag.descriptionResId)
        assertNull(CustomFileNameTemplate.problemOf("{date}_{source}_{contact_name}"))
        assertEquals(
            "20260611_143052.850+0000_Phone_in",
            fileNameTemplateExample("{date}_{source}_{direction}", java.util.TimeZone.getTimeZone("UTC")),
        )
    }

    @Test
    fun `both new texts exist in every language`() {
        val folders = res.listFiles { f -> f.isDirectory && f.name.startsWith("values") && File(f, "strings.xml").isFile }!!
        assertTrue(folders.size >= 18)
        val missing = folders.flatMap { folder ->
            val xml = folder.listFiles { f -> f.name.endsWith(".xml") }!!.joinToString("\n") { it.readText() }
            listOf("placeholder_source_desc", "settings_file_name_source_hint")
                .filter { name -> !Regex("""<string name="$name">[^<]*\S[^<]*</string>""").containsMatchIn(xml) }
                .map { "${folder.name}/$it" }
        }
        assertTrue(missing.toString(), missing.isEmpty())
        val hint = Regex("""<string name="settings_file_name_source_hint">([^<]*)</string>""")
        folders.forEach { folder ->
            val text = hint.find(File(folder, "strings_560.xml").readText())!!.groupValues[1]
            assertTrue("${folder.name}: the hint names both tags", "{source}" in text && "{date}" in text)
        }
    }
}
