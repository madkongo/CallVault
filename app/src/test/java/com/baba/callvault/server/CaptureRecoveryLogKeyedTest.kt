/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #569 round 2: incidents the direct capture keeps up to date have their own room, so they cannot push other notes out of the 8 slots. */
class CaptureRecoveryLogKeyedTest {

    private fun log() = CaptureRecoveryLog { "test" }

    @Test
    fun `keyed incidents never use the general slots`() {
        val l = log()
        repeat(8) { l.note("other$it", "fine") }
        repeat(8) { l.noteKeyed("direct death#$it", "code=-6") }
        val text = l.drain()
        for (i in 0 until 8) assertTrue("general note $i survives: $text", text.contains("other$i=fine"))
        assertTrue(text, text.contains("direct death#0"))
    }

    @Test
    fun `a keyed incident updates in place and a flood of keys beyond the room is counted, not stored`() {
        val l = log()
        repeat(50) { l.noteKeyed("direct reopen#1", "attempts=$it/5") }
        repeat(30) { l.noteKeyed("direct key#$it", "x") }
        val text = l.drain()
        assertEquals("one line for the updated incident", 1, Regex("direct reopen#1=").findAll(text).count())
        assertTrue(text, text.contains("attempts=49/5"))
        assertTrue(text, text.contains("more)"))
    }

    @Test
    fun `reset and drain forget the keyed incidents`() {
        val l = log()
        l.noteKeyed("direct death#1", "a")
        l.reset()
        assertEquals("", l.drain())
        l.noteKeyed("direct death#1", "b")
        assertTrue(l.drain().contains("direct death#1=b"))
        l.noteKeyed("direct death#1", "c")
        assertTrue(l.drain().contains("direct death#1=c"))
    }

    @Test
    fun `T18 the summary lists every line in the order it was first written, general and keyed together, and an update keeps its place`() {
        val l = log()
        l.noteKeyed("direct death#1", "first")
        l.note("sink", "second")
        l.noteKeyed("direct reopen#1", "third")
        l.note("mic", "fourth")
        l.noteKeyed("direct death#1", "first, updated")
        l.noteKeyed("direct mode", "fifth")

        val text = l.drain()

        val order = listOf("direct death#1=first, updated", "sink=second", "direct reopen#1=third", "mic=fourth", "direct mode=fifth").map { text.indexOf(it) }
        assertTrue(text, order.all { it >= 0 })
        assertEquals("in the order first written: $text", order.sorted(), order)
    }

    @Test
    fun `T18b the order starts again after a drain`() {
        val l = log()
        l.noteKeyed("direct hold#1", "a"); l.note("sink", "b")
        l.drain()
        l.note("sink", "c"); l.noteKeyed("direct hold#1", "d")
        val text = l.drain()
        assertTrue(text, text.indexOf("sink=c") < text.indexOf("direct hold#1=d"))
    }
}
