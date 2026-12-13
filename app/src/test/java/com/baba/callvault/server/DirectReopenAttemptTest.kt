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

/** BabApps #569 r7, design D10 and D12 (T52, T54): what a reopen attempt says when a step throws, and that a stop after the gate opens nothing. */
class DirectReopenAttemptTest {

    @Test
    fun `T52 a reopen whose start throws says which step and the class, never a message`() {
        val h = LoopHarness(
            stopAtMs = 20_000, firstScript = Script.diesAt(5_000),
            opens = MutableList(10) { OpenPlan.Ok(startFails = IllegalStateException("start refused for a private reason")) },
        )

        h.run()

        val text = h.recoveryText()
        assertTrue(text, h.startCalls >= 1)
        assertTrue(text, text.contains("last=start(IllegalStateException)"))
        assertTrue("no message text in the line: $text", !text.contains("private reason"))
    }

    @Test
    fun `T54 a stop that lands after the gate said open makes no open at all`() {
        val stopAtMs = 60_000L
        val h = LoopHarness(stopAtMs = stopAtMs, firstScript = Script.diesAt(5_000), opens = mutableListOf(OpenPlan.Ok()))
        // The witness is read only for the pre-open's sample: the stop flag is set while that read is in flight, so the gate still says open.
        h.managedAt = { h.stopRequested = true; true }
        // The session's stop sets its flag first and releases the reader's latch after it (DirectAudioRecorderSession.stop): in between, a park
        // returns "not released" although the flag is set. This time models that window: its parks end only on the latch (here, the stop time).
        val latchOnly = object : ReaderTime {
            override fun nowMs(): Long = h.time.nowMs()
            override fun park(ms: Long): Boolean {
                if (!h.stopRequested) h.time.park(ms) else h.clock.now += ms
                return h.clock.now >= stopAtMs
            }
        }
        val loop = DirectReadLoop(
            h.slot, h.queue, null, h.host, h.opener, h.watch, latchOnly,
            stopped = { h.stopRequested || h.clock.now >= stopAtMs }, recoveryLog = h.log,
        )

        loop.run()

        assertEquals("the stop came after the gate, before the open: ${h.events}", 0, h.openCalls)
        assertEquals("the dead record was released once", 1, h.first.releases)
    }
}
