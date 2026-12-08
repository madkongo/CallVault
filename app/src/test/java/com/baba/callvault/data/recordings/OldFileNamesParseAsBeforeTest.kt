/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * BabApps #464: names every earlier build wrote (all nine presets, with the date forms of every release) must read
 * back exactly as they did before the parser learned to read text written before the direction marker. Written
 * against the old parser first; they stay green after the change.
 */
class OldFileNamesParseAsBeforeTest {

    private val stamp = "20261126_194804.850+0000"
    private val number = "+351939991986"
    private val shownDate = "2026-11-26 19:48"

    private fun parse(name: String) = RecordingsRepository.parseName("$name.m4a")

    @Test
    fun `date direction number`() {
        val p = parse("${stamp}_in_$number")
        assertEquals(RecordingDirection.INCOMING, p.direction)
        assertEquals(number, p.number)
        assertNull(p.contactName)
        assertEquals(shownDate, p.displayDate)
        assertNotNull(p.startedAtMillis)
        assertEquals(RecordingDirection.OUTGOING, parse("${stamp}_out_$number").direction)
    }

    @Test
    fun `date direction contact reads a text that is not a number as the contact (BabApps #464 r2 M1)`() {
        val p = parse("${stamp}_in_John Doe")
        assertEquals(RecordingDirection.INCOMING, p.direction)
        assertNull(p.number)
        assertEquals("John Doe", p.contactName)
    }

    @Test
    fun `date direction number-like text stays the number, as before`() {
        val p = parse("${stamp}_in_+351939991986")
        assertEquals("+351939991986", p.number)
        assertNull(p.contactName)
    }

    @Test
    fun `date direction with nothing after it`() {
        val p = parse("${stamp}_out")
        assertEquals(RecordingDirection.OUTGOING, p.direction)
        assertNull(p.number)
        assertNull(p.contactName)
    }

    @Test
    fun `date number`() {
        val p = parse("${stamp}_$number")
        assertNull(p.direction)
        assertEquals(number, p.number)
        assertNull(p.contactName)
        assertEquals(shownDate, p.displayDate)
    }

    @Test
    fun `date contact`() {
        val p = parse("${stamp}_John Doe")
        assertEquals("John Doe", p.contactName)
        assertNull(p.number)
    }

    @Test
    fun `contact number date and number contact date`() {
        val a = parse("John Doe_${number}_$stamp")
        assertEquals("John Doe", a.contactName)
        assertEquals(number, a.number)
        val b = parse("${number}_John Doe_$stamp")
        assertEquals("John Doe", b.contactName)
        assertEquals(number, b.number)
    }

    @Test
    fun `contact date and number date`() {
        assertEquals("John Doe", parse("John Doe_$stamp").contactName)
        assertEquals(number, parse("${number}_$stamp").number)
    }

    @Test
    fun `honor preset`() {
        val p = parse("John Doe@${number}_20261126194804")
        assertEquals("John Doe", p.contactName)
        assertEquals(number, p.number)
        assertEquals(shownDate, p.displayDate)
    }

    @Test
    fun `older date forms without milliseconds or zone`() {
        listOf("20261126_194804", "20261126_194804.850", "20261126_194804+0200").forEach { s ->
            val p = parse("${s}_in_$number")
            assertEquals(s, RecordingDirection.INCOMING, p.direction)
            assertEquals(s, number, p.number)
            assertEquals(s, shownDate, p.displayDate)
            assertNotNull(s, p.startedAtMillis)
        }
    }

    @Test
    fun `an unreadable name with a marker still shows only what it did`() {
        val p = parse("recording_in_5551234")
        assertEquals(RecordingDirection.INCOMING, p.direction)
        assertEquals("5551234", p.number)
        assertNull(p.contactName)
    }
}
