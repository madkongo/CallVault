/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.data.recordings.AuthoredName
import com.baba.callvault.data.recordings.RecordingsRepository
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #464: the preview in Settings shows what will be written, milliseconds and time zone included. */
class FileNamePreviewMatchesRealNameTest {

    private val utc = TimeZone.getTimeZone("UTC")
    private val stamp = Regex("""\d{8}_\d{6}\.\d{3}[+-]\d{4}""")

    @Test
    fun `the date in the preview has milliseconds and a zone, like the real name`() {
        val example = fileNameTemplateExample("{date}_{direction}_{contact_name}", utc)
        assertEquals("20260611_143052.850+0000_in_John Doe", example)
    }

    @Test
    fun `the phone's own zone is what the preview shows`() {
        val plus3 = TimeZone.getTimeZone("GMT+03:00")
        assertTrue(fileNameTemplateExample("{date}", plus3).endsWith("+0300"))
    }

    @Test
    fun `every preset preview is a name the app writes, reads back and recognises`() {
        FILE_NAME_TEMPLATE_PRESETS.filter { it.template != HONOR_DIALER_TEMPLATE }.forEach { preset ->
            val example = fileNameTemplateExample(preset.template, utc)
            assertTrue("$example", stamp.containsMatchIn(example))
            assertTrue(example, AuthoredName.isCallVaultName("$example.m4a", preset.template))
            assertNotNull(example, RecordingsRepository.parseName("$example.m4a").startedAtMillis)
        }
    }

    @Test
    fun `the preview is the formatter's own rendering of the sample values`() {
        val template = "{contact_name}_{phone_number}_{date}_{direction}"
        val sample = RecordingFileNameFormatter.renderTemplate(
            template, fileNamePreviewSampleStart(utc), "in", "+15551234", "John Doe", "false", utc,
        )
        assertEquals(sample, fileNameTemplateExample(template, utc))
    }

    @Test
    fun `no tag leaks into a preview`() {
        FILE_NAME_TEMPLATE_PRESETS.forEach {
            val example = fileNameTemplateExample(it.template, utc)
            assertTrue(example, '{' !in example && '}' !in example)
        }
    }
}
