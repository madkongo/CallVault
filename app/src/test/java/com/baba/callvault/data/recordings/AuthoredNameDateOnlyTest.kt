/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.merge.MergeNaming
import com.baba.callvault.utils.FILE_NAME_TEMPLATE_PRESETS
import com.baba.callvault.utils.HONOR_DIALER_TEMPLATE
import com.baba.callvault.utils.RecordingFileNameFormatter
import java.util.Date
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * BabApps #464 round 2 (C1, H1, M1): the empty-tag form is recognised and written ONLY when the template holds the
 * full `{date}` tag, whose stamp (ms + zone) no other app writes. Every other template is exactly what it was at
 * 16540d719, so a bare day/time stamp from another app is never ours (retention and move delete what is ours).
 */
class AuthoredNameDateOnlyTest {

    private val utc = TimeZone.getTimeZone("UTC")
    private val savedZone = TimeZone.getDefault()
    @Before fun pinZone() = TimeZone.setDefault(utc)
    @After fun restoreZone() = TimeZone.setDefault(savedZone)

    private val startedAt = Date(1_795_722_484_850L)

    private fun ours(name: String, template: String) = AuthoredName.isCallVaultName(name, template)

    /** The grammar as it was at 16540d719, copied here as the baseline the new one may only narrow or equal. */
    private fun oldCompile(template: String): Regex {
        val tag = Regex("""\{[^{}]*\}""")
        val pattern = StringBuilder()
        var at = 0
        tag.findAll(template).forEach { m ->
            pattern.append(Regex.escape(template.substring(at, m.range.first)))
            pattern.append(
                when (m.value) {
                    "{date}" -> """\d{8}_\d{6}\.\d{3}[+-]\d{4}"""
                    "{date_compact}" -> """\d{14}"""
                    "{day}" -> """\d{8}"""
                    "{day-}" -> """\d{4}-\d{2}-\d{2}"""
                    "{time}" -> """\d{6}"""
                    "{time-}" -> """\d{2}-\d{2}-\d{2}"""
                    "{direction}" -> "(?:in|out)"
                    "{cross_country}" -> "(?:true|false)"
                    "{phone_number}", "{contact_name}" -> ".*"
                    else -> Regex.escape(m.value)
                }
            )
            at = m.range.last + 1
        }
        pattern.append(Regex.escape(template.substring(at)))
        return Regex(pattern.toString())
    }

    @Test
    fun `a bare day-and-time stamp from another app is not ours under a day-time template`() {
        assertFalse(ours("20240305_142210.m4a", "{phone_number}_{day}_{time}"))
        assertFalse(ours("20240305_142210.m4a", "{contact_name}_{day}_{time}"))
        assertFalse(ours("2024-03-05_14-22-10.m4a", "{contact_name}_{day-}_{time-}"))
        assertFalse(ours("2024-03-05_14-22-10.m4a", "{phone_number}_{day-}_{time-}"))
        assertFalse(ours("20240305_142210.m4a", "{contact_name}_{phone_number}_{day}_{time}"))
        assertFalse(ours("Call 20240305_142210.m4a", "Call {contact_name} {day}_{time}"))
    }

    @Test
    fun `a bare stamp is not ours under the Honor preset`() {
        assertFalse(ours("20240305142210.m4a", HONOR_DIALER_TEMPLATE))
        assertFalse(ours("x@20240305142210.m4a", HONOR_DIALER_TEMPLATE))
    }

    @Test
    fun `the date forms with a contact or number are still ours under a day-time template`() {
        assertTrue(ours("Dana_20240305_142210.m4a", "{contact_name}_{day}_{time}"))
        assertTrue(ours("_20240305_142210.m4a", "{contact_name}_{day}_{time}")) // the old renderer's stray separator
    }

    @Test
    fun `an empty tag with the full date is ours, with and without its separator`() {
        assertTrue(ours("20240305_142210.123+0000_in.m4a", "{contact_name}_{date}_{direction}"))
        assertTrue(ours("_20240305_142210.123+0000_in.m4a", "{contact_name}_{date}_{direction}"))
        assertTrue(ours("20240305_142210.123+0000.m4a", "{contact_name}_{phone_number}_{date}"))
    }

    @Test
    fun `templates without date render exactly as before, stray separator included`() {
        fun r(t: String, c: String, p: String) = RecordingFileNameFormatter.renderTemplate(t, startedAt, "in", p, c, "false", utc)
        assertEquals("_20261126_194804", r("{contact_name}_{day}_{time}", "", "+1555"))
        assertEquals("+1555__20261126_194804", r("{phone_number}_{contact_name}_{day}_{time}", "", "+1555"))
        assertEquals("@_20261126194804", r(HONOR_DIALER_TEMPLATE, "", ""))
        assertEquals("0612345678_", r("{phone_number}_{contact_name}", "", "0612345678"))
    }

    @Test
    fun `Honor with a hidden number keeps its at-underscore shape and still reads its date and start`() {
        val name = RecordingFileNameFormatter.renderTemplate(HONOR_DIALER_TEMPLATE, startedAt, "in", "", "", "false", utc)
        assertEquals("@_20261126194804", name)
        val p = RecordingsRepository.parseName("$name.m4a")
        assertNotNull(p.startedAtMillis)
        assertEquals("2026-11-26 19:48", p.displayDate)
        // The merge keeps its date reading too: it nudges the date, it does not append a counter.
        val bumped = MergeNaming.bumpedStem(name, 1)
        assertTrue(bumped, bumped.startsWith("@_2026112619480") && !bumped.endsWith("_1"))
    }

    @Test
    fun `the set of names matched is a subset of the old set plus only the date empty-tag shapes, for all 9 presets`() {
        val contacts = listOf("Dana", "")
        val phones = listOf("+15551234", "")
        val presets = FILE_NAME_TEMPLATE_PRESETS.map { it.template }
        assertEquals(9, presets.size)
        val foreign = listOf(
            "20240305_142210", "2024-03-05_14-22-10", "20240305142210", "x@20240305142210", "audio_2024-03-05_14-22-10",
            "Recording_20240305_142210", "in_20240305_142210", "@_20240305142210", "20240305_142210.123+0000",
            "20240305_142210.123+0000_in", "_20240305_142210.123+0000", "in",
        )
        fun renders(t: String) = contacts.flatMap { c -> phones.map { p ->
            RecordingFileNameFormatter.renderTemplate(t, startedAt, "in", p, c, "false", utc)
        } }
        val corpus = (presets.flatMap(::renders) + foreign +
            listOf("{day}_{time}", "{contact_name}_{day}_{time}", "{phone_number}_{day-}_{time-}").flatMap(::renders)).distinct()
        presets.forEach { template ->
            val old = oldCompile(template)
            val new = AuthoredName.compile(template)
            // every name the new formatter writes for this template is recognised
            renders(template).forEach { assertTrue("$template does not read back $it", new.matches(it)) }
            val fullStamp = Regex("""\d{8}_\d{6}\.\d{3}[+-]\d{4}""")
            corpus.forEach { name ->
                if (!new.matches(name) || old.matches(name)) return@forEach
                assertTrue("$template newly matches $name", "{date}" in template && fullStamp.containsMatchIn(name))
            }
            // and nothing the old grammar matched is lost
            corpus.filter { old.matches(it) }.forEach { assertTrue("$template lost $it", new.matches(it)) }
            if ("{date}" !in template) {
                corpus.forEach { assertEquals("$template / $it", old.matches(it), new.matches(it)) }
            }
        }
    }

    @Test
    fun `the date direction contact preset reads the contact as the contact and keeps a number as the number`() {
        val named = RecordingsRepository.parseName("20261126_194804.850+0000_in_John Doe.m4a")
        assertEquals("John Doe", named.contactName)
        assertEquals(null, named.number)
        val numbered = RecordingsRepository.parseName("20261126_194804.850+0000_in_+351939991986.m4a")
        assertEquals("+351939991986", numbered.number)
        assertEquals(null, numbered.contactName)
    }
}
