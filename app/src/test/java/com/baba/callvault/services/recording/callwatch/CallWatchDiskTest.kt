/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Fix round 1: the spare and held files on disk (rv-callwatch-build-gp H3, H6; sf HIGH no overwriting renames, MEDIUM delete result). */
class CallWatchDiskTest {
    @get:Rule val tmp = TemporaryFolder()
    private val now = 1_800_000_000_000L

    @Test fun `a part that could not be deleted is counted, the others are not`() {
        val ok = File(tmp.root, "a.audio").apply { writeText("x") }
        val stuck = File(tmp.root, "b.audio").apply { mkdirs(); File(this, "inside").writeText("x") } // a non-empty folder cannot be deleted
        val parts = listOf(ok, stuck, File(tmp.root, "gone.facts"))
        parts.forEach { it.delete() }
        assertEquals(1, CallWatchDisk.remaining(parts))
        assertFalse(ok.exists())
    }

    @Test fun `holding never writes over a call already held under the same name`() {
        val spare = tmp.newFolder("spare"); val held = tmp.newFolder("held")
        File(held, "a1.audio").writeText("first")
        File(held, "a1.facts").writeText("v=1;id=a1;n=1")
        File(spare, "a1.audio").writeText("second")
        File(spare, "a1.facts").writeText("v=1;id=a1;n=2")
        assertTrue(CallWatchDisk.moveInto(listOf(File(spare, "a1.audio"), File(spare, "a1.facts")), held))
        assertEquals(setOf("first", "second"), held.listFiles()!!.filter { it.name.endsWith(".audio") }.map { it.readText() }.toSet())
        val stems = held.listFiles()!!.groupBy { it.name.substringBefore('.') }
        assertEquals(2, stems.size)
        assertTrue(stems.values.all { parts -> parts.size == 2 })
    }

    @Test fun `held calls are counted by their audio`() {
        val held = tmp.newFolder("held")
        File(held, "a1.audio").writeText("x"); File(held, "a1.facts").writeText("v=1;id=a1")
        File(held, "b2.audio").writeText("y")
        File(held, "c3.facts").writeText("v=1;id=c3")
        assertEquals(2, CallWatchDisk.heldCount(held))
    }

    @Test fun `a spare being written is a live watch capture`() {
        val spare = tmp.newFolder("spare")
        File(spare, "a1.audio").apply { writeText("audio"); setLastModified(now - 1_000) }
        val w = CallWatchDisk.watchSpares(spare, now) { it.length() }
        assertTrue(w.live)
    }

    @Test fun `N1 - an ended spare with audio spares nobody (the disk rescue covers it)`() {
        val spare = tmp.newFolder("spare")
        File(spare, "a1.audio").apply { writeText("audio"); setLastModified(now - 600_000) }
        File(spare, "a1.facts").writeText("v=1;id=a1;end_cause=idle;host_pid=4242\n")
        val w = CallWatchDisk.watchSpares(spare, now) { it.length() }
        assertFalse(w.live)
        assertTrue(w.livePids.isEmpty())
    }

    @Test fun `N1 - a live spare names the recorder writing it`() {
        val spare = tmp.newFolder("spare")
        File(spare, "a1.audio").apply { writeText("audio"); setLastModified(now - 1_000) }
        File(spare, "a1.facts").writeText("v=1;id=a1;codec=aac;host_pid=4242;start_wall=${now - 60_000}\n")
        val w = CallWatchDisk.watchSpares(spare, now) { it.length() }
        assertTrue(w.live)
        assertEquals(setOf(4242), w.livePids)
    }

    @Test fun `N1 - a spare still growing past the watch's 4 h cap is not a live watch capture`() {
        val spare = tmp.newFolder("spare")
        File(spare, "a1.audio").apply { writeText("audio"); setLastModified(now - 1_000) }
        File(spare, "a1.facts").writeText("v=1;id=a1;host_pid=4242;start_wall=${now - CallWatchDisk.MAX_LIVE_MS - 1}\n")
        assertFalse(CallWatchDisk.watchSpares(spare, now) { it.length() }.live)
    }

    @Test fun `an empty spare is nobody's recording`() {
        val spare = tmp.newFolder("spare")
        File(spare, "a1.audio").apply { createNewFile(); setLastModified(now) }
        File(spare, "a1.facts").writeText("v=1;id=a1;host_pid=4242\n")
        val w = CallWatchDisk.watchSpares(spare, now) { it.length() }
        assertFalse(w.live)
        assertTrue(w.livePids.isEmpty())
    }
}
