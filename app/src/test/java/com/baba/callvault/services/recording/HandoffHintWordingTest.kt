/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HandoffHintWordingTest {
    @Test
    fun wrapHintNamesLocalSwitch() {
        val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
        val locales = res.listFiles().orEmpty().filter { it.resolve("strings_g09c.xml").isFile }
        assertTrue(locales.any { it.name == "values" })
        for (locale in locales) {
            val label = requireNotNull(locale.resolve("strings.xml").stringValue("settings_handoff_persist_label"))
            val hint = locale.resolve("strings_g09c.xml").stringValue("g09_handoff_not_used_wrap")
            assertTrue("${locale.name} hint should name $label", label.isNotBlank() && hint?.contains(label) == true)
        }
    }

    private fun File.stringValue(key: String): String? =
        Regex("""<string name="$key">(.*?)</string>""").find(readText())?.groupValues?.get(1)
}
