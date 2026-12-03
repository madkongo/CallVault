/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.UsbDefaultMode
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** W3-G06 §5.1 (#366): one line per streak of 3 short-lived recorders in 10 minutes; the `ps` dump once per streak. A fake clock, no wall time. */
class DeathStreakLineTest {
    private val facts = { DeathStreakLine.Facts(SafeLine.of(KeepAliveLines.DS_NO_DECISION), UsbDefaultMode.UNKNOWN, DeathStreakLine.ScreenFact.CHANGED) }

    /** A recorder arrives at [at] and dies [life] ms later. Returns the death's line. */
    private fun DeathStreakLine.cycle(at: Long, life: Long): SafeLine? {
        onRecorderUp(Any(), at)
        return onDeath(at + life, facts)
    }

    @Test
    fun `two short lives say nothing and the third says one line`() {
        val s = DeathStreakLine()
        assertNull(s.cycle(0, 5_000))
        assertNull(s.cycle(10_000, 5_000))
        val line = s.cycle(20_000, 5_000)
        assertNotNull(line)
        assertEquals(KeepAliveLines.DS_STREAK, line!!.template)
        assertTrue(line.render().contains("3 recorders"))
        assertTrue("the screen fact is carried", line.render().lowercase().contains("changed"))
        assertTrue("the lifetimes are carried", line.render().contains("5000, 5000, 5000 ms"))
    }

    @Test
    fun `a streak says its line once, however long it goes on`() {
        val s = DeathStreakLine()
        repeat(3) { s.cycle(it * 10_000L, 5_000) }
        assertNull(s.cycle(40_000, 5_000))
        assertNull(s.cycle(50_000, 5_000))
        assertEquals(5, s.streakDeaths())
    }

    @Test
    fun `a recorder that lives a minute ends the streak and the next streak is told again`() {
        val s = DeathStreakLine()
        repeat(3) { s.cycle(it * 10_000L, 5_000) }
        assertNull(s.cycle(100_000, DeathStreakLine.SHORT_LIFE_MS))
        assertEquals(0, s.streakDeaths())
        assertNull(s.cycle(300_000, 5_000))
        assertNull(s.cycle(310_000, 5_000))
        assertNotNull(s.cycle(320_000, 5_000))
    }

    @Test
    fun `deaths more than ten minutes apart are not a streak`() {
        val s = DeathStreakLine()
        assertNull(s.cycle(0, 5_000))
        assertNull(s.cycle(DeathStreakLine.WINDOW_MS, 5_000))
        assertNull(s.cycle(2 * DeathStreakLine.WINDOW_MS + 10_000, 5_000))
        assertEquals(1, s.streakDeaths())
    }

    @Test
    fun `a death of a recorder this process never saw arrive is not counted`() {
        val s = DeathStreakLine()
        assertNull(s.onDeath(1_000, facts))
        assertEquals(0, s.streakDeaths())
    }

    @Test
    fun `the same binder arriving again does not restart its lifetime`() {
        val s = DeathStreakLine()
        val binder = Any()
        s.onRecorderUp(binder, 0)
        s.onRecorderUp(binder, 50_000) // a repeated hand-over
        s.onDeath(70_000, facts) // lived 70 s: not a short life
        assertEquals(0, s.streakDeaths())
    }

    @Test
    fun `the ps dump is due outside a streak, once at the first relaunch of one, and not again until it ends`() {
        val s = DeathStreakLine()
        assertTrue("no death yet: as today", s.psDumpDue(0))
        s.noteDumpTaken(0)
        assertTrue("outside a streak nothing is remembered", s.psDumpDue(1))
        s.cycle(0, 5_000)
        s.cycle(10_000, 5_000)
        assertTrue("two short deaths are not a streak: every relaunch takes it", s.psDumpDue(16_000))
        s.noteDumpTaken(16_000)
        assertTrue("and taking it is not remembered", s.psDumpDue(17_000))
        s.cycle(20_000, 5_000)
        assertTrue("the first relaunch of a streak", s.psDumpDue(26_000))
        s.noteDumpTaken(26_000)
        s.cycle(30_000, 5_000)
        assertFalse("the next relaunch of the streak", s.psDumpDue(36_000))
        s.cycle(40_000, DeathStreakLine.SHORT_LIFE_MS)
        assertTrue("the streak ended", s.psDumpDue(110_000))
    }

    @Test
    fun `the dump is due again once the window has passed`() {
        val s = DeathStreakLine()
        s.cycle(0, 5_000); s.cycle(10_000, 5_000); s.cycle(20_000, 5_000)
        s.noteDumpTaken(26_000)
        assertFalse(s.psDumpDue(27_000))
        assertTrue(s.psDumpDue(DeathStreakLine.WINDOW_MS + 26_000))
    }
}
