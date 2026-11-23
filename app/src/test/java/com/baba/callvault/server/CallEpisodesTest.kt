/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Test

class CallEpisodesTest {
    private fun fed(vararg polls: Boolean?) = CallEpisodes().apply { polls.forEach(::onPoll) }

    @Test fun `a call up the whole time is one episode`() = assertEquals("call_episodes=1 unreadable=0", fed(true, true, true).fact())
    @Test fun `a call that ended and no call after it is still one episode`() = assertEquals("call_episodes=1 unreadable=0", fed(true, true, false, false).fact())
    @Test fun `a call, a quiet gap, then another call is two episodes`() = assertEquals("call_episodes=2 unreadable=0", fed(true, false, false, true, true).fact())
    @Test fun `no call seen at all is zero episodes`() = assertEquals("call_episodes=0 unreadable=0", fed(false, false).fact())
    @Test fun `any unreadable poll is remembered`() = assertEquals("call_episodes=1 unreadable=1", fed(true, null, true).fact())
    @Test fun `reset starts a new recording from zero`() {
        val e = fed(true, false, true, null)
        e.reset()
        assertEquals("call_episodes=0 unreadable=0", e.fact())
    }

    @Test
    fun `the watch feeds the combined call signal into the episodes while the app is gone`() {
        val ep = CallEpisodes()
        val w = OrphanWatch(OrphanSelfStop(quietMs = 5_000), mayRestart = false, diedAt = 0, episodes = ep)
        fun tick(t: Long, callUp: Boolean?) = w.step(t, true, true, false, false, callUp, false, packageStopped = { false })
        tick(0, true); tick(1_000, false); tick(2_000, true)
        assertEquals("call_episodes=2 unreadable=0", ep.fact())
    }
}
