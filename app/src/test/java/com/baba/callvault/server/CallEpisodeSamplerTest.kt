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
import org.junit.Assert.assertTrue
import org.junit.Test

/** The session-long episode counter (N16c): it must count with no app-death watch, as in the Shizuku host. */
class CallEpisodeSamplerTest {
    private class Rig(vararg reads: Any?) {
        val episodes = CallEpisodes()
        var recording = true
        var current = true
        private val queue = ArrayDeque(reads.toList())
        val sampler = CallEpisodeSampler(
            read = { val v = queue.removeFirstOrNull(); if (v is Throwable) throw v else v as Boolean? },
            isRecording = { recording },
            isCurrent = { current },
            episodes = episodes,
        )
        fun ticks(n: Int) = repeat(n) { sampler.tick() }
    }

    @Test fun `a call up then down is one episode with no app death at all`() {
        val r = Rig(true, true, false, false, false)
        r.ticks(5)
        assertEquals("call_episodes=1 unreadable=0", r.episodes.fact())
    }

    @Test fun `a call up from the first tick is one episode`() {
        val r = Rig(true, true, true)
        r.ticks(3)
        assertEquals("call_episodes=1 unreadable=0", r.episodes.fact())
    }

    @Test fun `call, a gap of two ticks, then another call is two episodes`() {
        val r = Rig(true, false, false, true)
        r.ticks(4)
        assertEquals("call_episodes=2 unreadable=0", r.episodes.fact())
    }

    @Test fun `a single down tick mid call is not a gap`() {
        val r = Rig(true, false, true, true)
        r.ticks(4)
        assertEquals("call_episodes=1 unreadable=0", r.episodes.fact())
    }

    @Test fun `an unreadable poll is remembered`() {
        val r = Rig(true, null, true)
        r.ticks(3)
        assertEquals("call_episodes=1 unreadable=1", r.episodes.fact())
    }

    @Test fun `a throwing read counts as unreadable and the loop survives`() {
        val r = Rig(true, IllegalStateException("boom"), true)
        r.ticks(3)
        assertEquals("call_episodes=1 unreadable=1", r.episodes.fact())
    }

    @Test fun `it stops when the recording ends and reads nothing more`() {
        val r = Rig(true, true)
        assertTrue(r.sampler.tick())
        r.recording = false
        assertFalse(r.sampler.tick())
        assertEquals("call_episodes=1 unreadable=0", r.episodes.fact())
    }

    @Test fun `a newer session stops the old loop`() {
        val r = Rig(true)
        r.current = false
        assertFalse(r.sampler.tick())
        assertEquals("call_episodes=0 unreadable=0", r.episodes.fact())
    }
}

class CallEpisodeCombineTest {
    @Test fun `any signal up means a call is up even if another is unreadable`() =
        assertEquals(true, CallEpisodeSampler.combine(null, false, listOf(true)))
    @Test fun `unreadable with nothing up is unreadable`() =
        assertEquals(null, CallEpisodeSampler.combine(false, null, listOf(false)))
    @Test fun `all down is down`() =
        assertEquals(false, CallEpisodeSampler.combine(false, false, listOf(false)))
}
