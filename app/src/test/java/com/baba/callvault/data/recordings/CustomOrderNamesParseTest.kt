/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.utils.FILE_NAME_TEMPLATE_PRESETS
import com.baba.callvault.utils.RecordingFileNameFormatter
import java.util.Date
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * BabApps #464: a template with text before the direction marker ("{contact_name}_{phone_number}_{date}_{direction}")
 * lost the contact and the number in the list, and an empty {contact_name} left a stray "_" in the name.
 * Every name below is produced by the real renderer, then read back by the real parser.
 */
class CustomOrderNamesParseTest {

    private val utc = TimeZone.getTimeZone("UTC")
    private val savedZone = TimeZone.getDefault()

    // {day}/{time} names carry no zone, so the parser reads them in the phone's zone: pin it.
    @Before fun pinZone() = TimeZone.setDefault(utc)
    @After fun restoreZone() = TimeZone.setDefault(savedZone)

    private val startedAt = Date(1_795_722_484_850L) // 2026-11-26 19:48:04.850 UTC
    private val person = "John Doe"
    private val number = "+351939991986"

    private fun render(template: String, contact: String, phone: String, started: Date = startedAt) =
        RecordingFileNameFormatter.renderTemplate(
            template = template, startedAt = started, direction = "in", phone = phone,
            contact = contact, crossCountry = "false", timeZone = utc,
        ) + ".m4a"

    private val orders = listOf(
        "{contact_name}_{phone_number}_{date}_{direction}",
        "{direction}_{date}_{contact_name}_{phone_number}",
        "{direction}_{contact_name}_{phone_number}_{date}",
        "{contact_name}_{direction}_{date}_{phone_number}",
        "{contact_name}_{direction}_{phone_number}_{date}",
        "{phone_number}_{contact_name}_{date}_{direction}",
        "{phone_number}_{date}_{direction}",
        "{date}_{contact_name}_{phone_number}_{direction}",
        "{date}_{contact_name}_{direction}_{phone_number}",
        "{date}_{direction}_{contact_name}_{phone_number}",
        "{contact_name}_{date}_{direction}",
        "{direction}_{date}_{phone_number}",
        "{day}_{time}_{direction}_{contact_name}_{phone_number}",
        "{contact_name}_{phone_number}_{day}_{time}_{direction}",
    ) + FILE_NAME_TEMPLATE_PRESETS.map { it.template }.filter { "{date_compact}" !in it }

    @Test
    fun `every order reads back its direction, date, contact and number, whichever of them is empty`() {
        val cases = listOf(person to number, "" to number, person to "", "" to "")
        orders.forEach { template ->
            cases.forEach { (contact, phone) ->
                val name = render(template, contact, phone)
                val p = RecordingsRepository.parseName(name)
                val label = "$template contact='$contact' phone='$phone' -> $name"
                // {day}/{time} names have no milliseconds.
                val wantStart = if ("{date}" in template) startedAt.time else startedAt.time - 850
                assertEquals(label, wantStart, p.startedAtMillis)
                assertEquals(label, "2026-11-26 19:48", p.displayDate)
                if ("{direction}" in template) assertEquals(label, RecordingDirection.INCOMING, p.direction)
                else assertNull(label, p.direction)
                // "{date}_{direction}_{contact}[_{number}]" with no number is the one shape the list has always read
                // as a number slot (no way to tell a name from a number there); pinned by OldFileNamesParseAsBeforeTest.
                val legacyNameInNumberSlot = (template.startsWith("{date}_{direction}_") || template.startsWith("{day}_{time}_{direction}_")) && contact.isNotEmpty() &&
                    ("{phone_number}" !in template || phone.isEmpty())
                if (legacyNameInNumberSlot) return@forEach
                val wantContact = contact.takeIf { "{contact_name}" in template && it.isNotEmpty() }
                val wantNumber = phone.takeIf { "{phone_number}" in template && it.isNotEmpty() }
                assertEquals("$label contact", wantContact, p.contactName)
                assertEquals("$label number", wantNumber, p.number)
            }
        }
    }

    @Test
    fun `the name from the report keeps its contact and number`() {
        val p = RecordingsRepository.parseName("John Doe_+351939991986_20261126_194804.850+0000_in.m4a")
        assertEquals("John Doe", p.contactName)
        assertEquals("+351939991986", p.number)
        assertEquals(RecordingDirection.INCOMING, p.direction)
        assertEquals("2026-11-26 19:48", p.displayDate)
    }

    @Test
    fun `a number with no contact written before the marker is still the number`() {
        val p = RecordingsRepository.parseName("+351939991986_20261126_194804.850+0000_in.m4a")
        assertEquals("+351939991986", p.number)
        assertNull(p.contactName)
        assertEquals(RecordingDirection.OUTGOING, RecordingsRepository.parseName("+351939991986_20261126_194804.850+0000_out.m4a").direction)
    }

    @Test
    fun `an empty contact leaves no leading, trailing or doubled separator`() {
        // Only a template with the full {date} drops the separator; the others render as they always did.
        orders.filter { "{date}" in it }.forEach { template ->
            listOf(person to number, "" to number, person to "", "" to "").forEach { (c, ph) ->
                val base = render(template, c, ph).removeSuffix(".m4a")
                assertFalse("$template -> $base", base.startsWith("_") || base.endsWith("_") || base.contains("__"))
            }
        }
    }

    @Test
    fun `the report's template renders without a stray underscore when the contact is empty`() {
        assertEquals(
            "+351939991986_20261126_194804.850+0000_in.m4a",
            render("{contact_name}_{phone_number}_{date}_{direction}", "", number),
        )
        assertEquals("20261126_194804.850+0000_in.m4a", render("{date}_{contact_name}_{direction}", "", number))
        assertEquals("20261126_194804.850+0000.m4a", render("{contact_name}_{phone_number}_{date}", "", ""))
        assertEquals("call-20261126_194804.850+0000.m4a", render("call-{contact_name}-{date}", "", ""))
        assertEquals("20261126_194804.850+0000.m4a", render("{contact_name} {date}", "", ""))
    }

    @Test
    fun `a filled template renders exactly as before`() {
        assertEquals(
            "John Doe_+351939991986_20261126_194804.850+0000_in.m4a",
            render("{contact_name}_{phone_number}_{date}_{direction}", person, number),
        )
    }

    @Test
    fun `two calls a millisecond apart never share a name`() {
        val a = render("{contact_name}_{phone_number}_{date}_{direction}", "", number)
        val b = render("{contact_name}_{phone_number}_{date}_{direction}", "", number, Date(startedAt.time + 1))
        assertNotEquals(a, b)
    }

    @Test
    fun `the app still recognises as its own every name an empty tag produces`() {
        orders.forEach { template ->
            listOf(person to number, "" to number, person to "", "" to "").forEach { (c, ph) ->
                val name = render(template, c, ph)
                assertTrue("$template -> $name", AuthoredName.isCallVaultName(name, template))
            }
        }
    }

    @Test
    fun `merging a name written by an empty tag still moves its date`() {
        val stem = render("{contact_name}_{phone_number}_{date}_{direction}", "", number).removeSuffix(".m4a")
        val bumped = com.baba.callvault.data.merge.MergeNaming.bumpedStem(stem, 1)
        assertEquals("+351939991986_20261126_194804.851+0000_in", bumped)
    }
}
