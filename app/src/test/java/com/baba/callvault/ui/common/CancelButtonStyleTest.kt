/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N2-140 (BabApps #441, G11-D): Cancel is the plain, safe choice ([ConfirmDialog]'s rule), never tinted as a warning.
 * A source scan, because the app has no Compose UI test harness: every button whose label is general_cancel must carry
 * no error colour, and in the two dialogs the review named it must be a plain TextButton with no colours at all.
 */
class CancelButtonStyleTest {

    private val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }

    /** The button call that encloses each general_cancel label: from the last "Button(" before it to the label. */
    private fun cancelButtons(source: String): List<String> =
        Regex("""R\.string\.general_cancel""").findAll(source).map { m ->
            val before = source.substring(0, m.range.first)
            val start = Regex("""\b\w*Button\(""").findAll(before).lastOrNull()?.range?.first ?: 0
            source.substring(start, m.range.last + 1)
        }.toList()

    @Test
    fun `no Cancel button anywhere is tinted with the error colour`() {
        val offenders = root.walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
            cancelButtons(file.readText()).filter { it.contains("colorScheme.error") }.map { "${file.name}: ${it.lineSequence().first()}" }
        }.toList()
        assertTrue("red Cancel buttons: $offenders", offenders.isEmpty())
    }

    @Test
    fun `the contact picker and the file-name dialog use a plain TextButton for Cancel`() {
        listOf("ContactSelectionDialog.kt", "FileNameFormatDialog.kt").forEach { name ->
            val file = root.walkTopDown().single { it.name == name }
            val buttons = cancelButtons(file.readText())
            assertTrue("$name has no Cancel button", buttons.isNotEmpty())
            buttons.forEach { button ->
                assertTrue("$name: Cancel must be a TextButton: $button", button.startsWith("TextButton("))
                assertTrue("$name: Cancel must carry no colours: $button", !button.contains("colors"))
            }
        }
    }
}
