/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #569 round 2: the audio mode is read off the capture's reader thread and the reader only reads a cache that says how old it is. */
class ModeCacheTest {

    private var now = 0L
    private var reads = 0
    private var answer: Int? = CallMode.IN_CALL

    private fun cache(alwaysWanted: Boolean = false) = ModeCache({ reads++; answer }, { now }, alwaysWanted)

    @Test
    fun `nothing is known before the first refresh, and the first refresh reads once`() {
        val c = cache()
        assertNull(c.modeNow())
        c.refreshIfDue(); c.refreshIfDue()
        assertEquals(1, reads)
        assertEquals(CallMode.IN_CALL, c.modeNow())
    }

    @Test
    fun `a sample older than the read gap is no answer, like a missed read`() {
        val c = cache()
        c.refreshIfDue()
        now = LegacyModeGate.MAX_READ_GAP_MS
        assertEquals(CallMode.IN_CALL, c.modeNow())
        now = LegacyModeGate.MAX_READ_GAP_MS + 1
        assertNull(c.modeNow())
    }

    @Test
    fun `nobody asking means no more reads after the first one`() {
        val c = cache()
        repeat(100) { now += 100; c.refreshIfDue() }
        assertEquals("one read in 10 s of an ordinary call", 1, reads)
    }

    @Test
    fun `when the reader wants the mode it is refreshed about once a second, never faster`() {
        val c = cache()
        c.refreshIfDue()
        c.want(true)
        repeat(100) { now += 100; c.refreshIfDue() }
        assertTrue("reads in 10 s: $reads", reads in 10..12)
        c.want(false)
        val before = reads
        repeat(100) { now += 100; c.refreshIfDue() }
        assertEquals(before, reads)
    }

    @Test
    fun `a composite session is always wanted`() {
        val c = cache(alwaysWanted = true)
        c.refreshIfDue()
        c.want(false)
        repeat(50) { now += 100; c.refreshIfDue() }
        assertTrue("reads in 5 s: $reads", reads in 5..7)
    }

    @Test
    fun `an IN_CALL once seen stays seen, and an unreadable or throwing read is no mode`() {
        val c = cache()
        c.refreshIfDue()
        assertTrue(c.everInCall)
        c.want(true)
        answer = CallMode.NORMAL
        now += 1_000; c.refreshIfDue()
        assertEquals(CallMode.NORMAL, c.modeNow())
        assertTrue(c.everInCall)
        answer = null
        now += 1_000; c.refreshIfDue()
        assertNull(c.modeNow())

        val boom = ModeCache({ throw IllegalStateException("binder") }, { now }, true)
        boom.refreshIfDue()
        assertNull(boom.modeNow())
        assertFalse(boom.everInCall)
    }
}
