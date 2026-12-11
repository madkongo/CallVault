/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.data.health.CallLogEntry
import com.baba.callvault.system.storage.repair.OriginalReading.CallMatch
import com.baba.callvault.system.storage.repair.RateFromReading.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rate reading of a 2.5.1 original (G02-E2 brief, correction 3): L is the latest end minus the earliest start of a UNIQUE call-log
 * match and the file name's time to its last-modified time. Anything else is AMBIGUOUS, and nothing is published.
 */
class OriginalReadingTest {
    private val survivors = listOf(48_000, 44_100)
    private val name = 1_000_000L

    private fun frames(seconds: Double, rate: Int) = (seconds * rate / 1024).toLong()
    private fun call(start: Long, seconds: Long) = CallLogEntry(start, seconds, isIncoming = true, label = null)

    private fun decide(call: CallMatch, nameStart: Long?, mtime: Long?, audioSeconds: Double, clockChanged: Boolean = false): Decision {
        val inputs = OriginalReading.inputs(call, nameStart, mtime, clockChanged, wallNowMs = 9_000_000L, elapsedNowMs = 5_000L, bootNow = 3)
        return RateFromReading.decide(frames(audioSeconds, 48_000), survivors, RateFromReading.reading(inputs))
    }

    @Test
    fun `exactly one call fits the name's time - it is the match, with its start and end`() {
        val m = OriginalReading.match(listOf(call(name - 2_000L, 62), call(name - 3_600_000L, 30)), name)
        assertEquals(CallMatch.Unique(name - 2_000L, name - 2_000L + 62_000L), m)
    }

    @Test
    fun `two calls fit the name's time - AMBIGUOUS, nothing is decided`() {
        val m = OriginalReading.match(listOf(call(name - 2_000L, 62), call(name - 120_000L, 200)), name)
        assertEquals(CallMatch.Ambiguous, m)
        assertTrue(decide(m, name, name + 60_000L, 60.0) is Decision.Ambiguous)
    }

    @Test
    fun `no call log to read, or no name time, is no call source`() {
        assertEquals(CallMatch.Unreadable, OriginalReading.match(null, name))
        assertEquals(CallMatch.Unreadable, OriginalReading.match(listOf(call(name, 60)), null))
        assertEquals(CallMatch.None, OriginalReading.match(listOf(call(name - 3_600_000L, 60)), name))
    }

    @Test
    fun `the name's time to the mtime alone decides 48 for a 48 kHz file of that length`() {
        assertEquals(Decision.Decided(48_000), decide(CallMatch.Unreadable, name, name + 60_000L, 60.0))
    }

    @Test
    fun `the latest end wins - a call that ended after the mtime lengthens L, and a long L is AMBIGUOUS, never 44_1`() {
        // The mtime says 60 s, the call log says the call ran on for 70 s: L is 70 s, 44.1 is possible too, so nothing is decided.
        val d = decide(CallMatch.Unique(name, name + 70_000L), name, name + 60_000L, 60.0)
        assertTrue("got $d", d is Decision.Ambiguous)
    }

    @Test
    fun `the earliest start wins - a ring before the name's time lengthens L, and the result is AMBIGUOUS, never 44_1`() {
        assertEquals("the control: no ring decides", Decision.Decided(48_000), decide(CallMatch.Unreadable, name, name + 60_000L, 60.0))
        val d = decide(CallMatch.Unique(name - 9_000L, name + 60_000L), name, name + 60_000L, 60.0)
        assertTrue("got $d", d is Decision.Ambiguous)
    }

    @Test
    fun `a unique call that agrees with the name and the mtime decides 48`() {
        assertEquals(Decision.Decided(48_000), decide(CallMatch.Unique(name, name + 60_000L), name, name + 60_000L, 60.0))
    }

    @Test
    fun `no name time and no call is no reading - AMBIGUOUS`() {
        val r = RateFromReading.reading(OriginalReading.inputs(CallMatch.Unreadable, null, name + 60_000L, false, 9_000_000L, 5_000L, 3))
        assertNull(r.lengthMs)
        assertTrue(decide(CallMatch.Unreadable, null, name + 60_000L, 60.0) is Decision.Ambiguous)
    }

    @Test
    fun `no mtime but a unique call still bounds the file`() {
        assertEquals(Decision.Decided(48_000), decide(CallMatch.Unique(name, name + 60_000L), name, null, 60.0))
    }

    @Test
    fun `a clock change logged inside the window is AMBIGUOUS`() {
        assertEquals("the control: the same file with no change decides", Decision.Decided(48_000), decide(CallMatch.Unreadable, name, name + 60_000L, 60.0))
        assertTrue(decide(CallMatch.Unreadable, name, name + 60_000L, 60.0, clockChanged = true) is Decision.Ambiguous)
    }

    @Test
    fun `the late publish mtime of a 2_5_1 file is AMBIGUOUS`() {
        assertTrue(decide(CallMatch.None, name, name + 10 * 60_000L, 60.0) is Decision.Ambiguous)
    }
}
