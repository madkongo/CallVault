package com.baba.callvault.system.storage.repair

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** R3-1: the log has one writer that never touches a note; rotation loses no line; unreadable means a change is possible. */
class ClockChangeLogTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `append writes one line and opens no note`() {
        val dir = tmp.newFolder("repair")
        val note = java.io.File(dir.parentFile, "rec_wait_1.tmp.note").apply { writeText("v=1") }
        val before = note.lastModified()
        ClockChangeLog.append(dir, ClockChangeLog.Line(5_000, 1_700_000_000_000, 3))
        assertEquals(listOf(ClockChangeLog.Line(5_000, 1_700_000_000_000, 3)), ClockChangeLog.read(dir))
        assertEquals("v=1", note.readText())
        assertEquals(before, note.lastModified())
    }

    @Test
    fun `rotation at 64 KiB with an append after it - every line is found in log or old`() {
        val dir = tmp.newFolder("repair")
        var n = 0
        while (java.io.File(dir, ClockChangeLog.NAME).length() < ClockChangeLog.ROTATE_BYTES) {
            ClockChangeLog.append(dir, ClockChangeLog.Line(n.toLong(), n.toLong(), 1)); n++
        }
        assertTrue(ClockChangeLog.rotateIfNeeded(dir))
        ClockChangeLog.append(dir, ClockChangeLog.Line(999_999, 999_999, 1))
        val lines = ClockChangeLog.read(dir)!!
        assertEquals(n + 1, lines.size)
        assertTrue(lines.any { it.elapsedMs == 999_999L })
    }

    @Test
    fun `an unreadable or torn log is unknown, which counts as a change`() {
        val dir = tmp.newFolder("repair")
        java.io.File(dir, ClockChangeLog.NAME).writeText("12 34 1\n56 7")
        assertNull(ClockChangeLog.read(dir))
        assertTrue(ClockChangeLog.changedDuring(null, 1, 0, 0, 0))
    }

    @Test
    fun `a change counts during the call by boot and elapsed, or by the wall window when no elapsed start`() {
        val lines = listOf(ClockChangeLog.Line(elapsedMs = 50_000, wallMs = 1_000_000, bootCount = 4))
        assertTrue(ClockChangeLog.changedDuring(lines, noteBoot = 4, noteStartedElapsedMs = 40_000, startWallMs = null, rawLastModifiedMs = null))
        assertFalse(ClockChangeLog.changedDuring(lines, noteBoot = 4, noteStartedElapsedMs = 60_000, startWallMs = null, rawLastModifiedMs = null))
        assertFalse(ClockChangeLog.changedDuring(lines, noteBoot = 5, noteStartedElapsedMs = 40_000, startWallMs = null, rawLastModifiedMs = null))
        assertTrue(ClockChangeLog.changedDuring(lines, noteBoot = null, noteStartedElapsedMs = null, startWallMs = 990_000, rawLastModifiedMs = 995_000))
        assertFalse(ClockChangeLog.changedDuring(lines, noteBoot = null, noteStartedElapsedMs = null, startWallMs = 2_000_000, rawLastModifiedMs = 2_100_000))
        assertFalse(ClockChangeLog.changedDuring(emptyList(), 4, 0, 0, 0))
    }
}
