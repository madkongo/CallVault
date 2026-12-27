/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.utils.FILE_NAME_TEMPLATE_PRESETS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSearchTest {

    private val texts = mapOf(
        "VoipIgnoreContactsRow" to SettingsSearch.normalize("Skip ignored contacts on app calls whatsapp telegram"),
        "IgnoreContactsIncomingRow" to SettingsSearch.normalize("Ignored contacts incoming calls"),
        "ConnectionRows" to SettingsSearch.normalize("Wireless debugging wifi usb"),
    )

    @Test
    fun `every word must match, anywhere in the row`() {
        assertEquals(setOf("VoipIgnoreContactsRow"), SettingsSearch.matchingRows(texts, "contacts whatsapp"))
        assertEquals(setOf("VoipIgnoreContactsRow", "IgnoreContactsIncomingRow"), SettingsSearch.matchingRows(texts, "contacts"))
    }

    @Test
    fun `case and accents do not matter`() {
        assertEquals(setOf("ConnectionRows"), SettingsSearch.matchingRows(texts, "WIFI"))
        assertEquals("telephone", SettingsSearch.normalize("Téléphone"))
    }

    @Test
    fun `a blank query matches nothing rather than everything`() {
        assertTrue(SettingsSearch.matchingRows(texts, "   ").isEmpty())
    }

    @Test
    fun `a match on a folded row shows the switch that unfolds it`() {
        val matches = setOf("AfterCallAskStyleRow")
        val folded = setOf("AfterCallAskStyleRow", "AfterCallUnansweredRow")
        assertTrue(SettingsSearch.isShown(matches, "AfterCallModeRow", unfolds = folded))
        assertFalse(SettingsSearch.isShown(matches, "AfterCallModeRow", unfolds = emptySet()))
        assertFalse(SettingsSearch.isShown(setOf("VibrationRow"), "AfterCallModeRow", unfolds = folded))
        assertTrue(SettingsSearch.isShown(null, "AfterCallModeRow", unfolds = emptySet()))
    }

    @Test
    fun `every settings row can be searched`() {
        // A new row must be added to SettingsSearchIndex, or the search would never find it.
        val rows = SettingsGroup.entries.flatMap { SettingsGroups.rowsOf(it) }.toSet()
        assertEquals(emptySet<String>(), rows - SettingsSearchIndex.rows.keys)
        val empty = SettingsSearchIndex.rows.filter { (name, e) -> name in rows && e.strings.isEmpty() && e.words.isEmpty() }.keys
        assertEquals("rows with nothing to find them by", emptySet<String>(), empty)
    }

    @Test
    fun `the switch for the pop-up messages about recording is found by the words people use for them`() {
        val texts = SettingsSearchIndex.rows.mapValues { (_, e) -> SettingsSearch.normalize(e.words.joinToString(" ")) }
        val queries = listOf("notification", "Notifications", "popup", "pop-up", "overlay", "recording started", "Ειδοποίηση", "Powiadomienie", "Notificação", "Уведомление")
        assertEquals(emptyList<String>(), queries.filterNot { "CallPopupsRow" in SettingsSearch.matchingRows(texts, it) })
    }

    @Test
    fun `every file-name preset can be found by its name`() {
        // The presets live in utils/, outside ui/, which SettingsSearchScan reads, so "honor" found nothing.
        val strings = SettingsSearchIndex.rows.getValue("FileNameTemplateRow").strings
        val missing = FILE_NAME_TEMPLATE_PRESETS.map { it.labelRes }.filterNot { it in strings }
        assertEquals(emptyList<Int>(), missing)
        assertTrue("honor" in SettingsSearchIndex.rows.getValue("FileNameTemplateRow").words)
    }

    @Test
    fun `a search for shizuku or sui finds the mode row, and the app list is found as a calling-app list`() {
        val texts = SettingsSearchIndex.rows.mapValues { (_, e) -> SettingsSearch.normalize(e.words.joinToString(" ")) }
        assertTrue(SettingsSearchIndex.MODE_ROW in SettingsSearch.matchingRows(texts, "Shizuku"))
        assertTrue(SettingsSearchIndex.MODE_ROW in SettingsSearch.matchingRows(texts, "sui"))
        assertTrue("VoipAppPicker" in SettingsSearch.matchingRows(texts, "treat as calling"))
        assertTrue("VoipAppPicker" in SettingsSearch.matchingRows(texts, "voice audio not recorded"))
    }
}
