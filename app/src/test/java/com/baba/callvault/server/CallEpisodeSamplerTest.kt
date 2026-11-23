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
        val logs = mutableListOf<String>()
        var clock = 0L
        var names: List<String> = emptyList()
        val sampler = CallEpisodeSampler(
            read = { val v = queue.removeFirstOrNull(); if (v is Throwable) throw v else v as Boolean? },
            unreadableNames = { names },
            now = { clock },
            log = { logs += it },
            isRecording = { recording },
            isCurrent = { current },
            episodes = episodes,
        )
        fun ticks(n: Int) = repeat(n) { clock += 1_000; sampler.tick() }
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

    @Test fun `a single down tick between two calls IS a gap (a false full is worse than a false cut-off)`() {
        val r = Rig(true, false, true)
        r.ticks(3)
        assertEquals("call_episodes=2 unreadable=0", r.episodes.fact())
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

class CallEpisodeSamplerLoggingTest {
    @Test fun `each new episode is logged with its offset and the first null of a signal once by name`() {
        val q = ArrayDeque<Boolean?>(listOf(true, null, null, false, true)); val logs = mutableListOf<String>(); var clock = 0L
        val s = CallEpisodeSampler(read = { q.removeFirst() }, unreadableNames = { listOf("Telecom in-call flag") }, isRecording = { true },
            isCurrent = { true }, episodes = CallEpisodes(), now = { clock }, log = { logs += it })
        repeat(5) { clock += 1_000; s.tick() }
        assertEquals(2, logs.count { it.contains("episode") && it.contains("began") })
        assertTrue(logs.any { it.contains("episode 1") && it.contains("+1s") })
        assertTrue(logs.any { it.contains("episode 2") && it.contains("+5s") })
        assertEquals(1, logs.count { it.contains("Telecom in-call flag") })
    }

    @Test fun `the end of the session logs one summary line`() {
        var rec = true; val logs = mutableListOf<String>(); val q = ArrayDeque<Boolean?>(listOf(true))
        val s = CallEpisodeSampler(read = { q.removeFirst() }, isRecording = { rec }, isCurrent = { true },
            episodes = CallEpisodes(), now = { 0L }, log = { logs += it })
        s.tick(); rec = false; s.tick(); s.tick()
        assertEquals(1, logs.count { it.contains("episodes=1 unreadable=0") })
    }
}

class EpisodeSamplerLauncherTest {
    @Test fun `a thread that cannot start marks the episodes unreadable and does not throw`() {
        val ep = CallEpisodes(); val logs = mutableListOf<String>()
        EpisodeSamplerLauncher.launch(ep, { logs += it }) { throw OutOfMemoryError("no thread") }
        assertEquals("call_episodes=0 unreadable=1", ep.fact())
        assertEquals(1, logs.size)
    }

    @Test fun `a thread that starts leaves the episodes alone`() {
        val ep = CallEpisodes(); var started = false
        EpisodeSamplerLauncher.launch(ep, {}) { started = true }
        assertTrue(started)
        assertEquals("call_episodes=0 unreadable=0", ep.fact())
    }
}

class EpisodeDetailTest {
    @Test fun `the detail names episodes, first unreadable signals with offsets, unsupported signals and the sampler state`() {
        val d = EpisodeDetail()
        d.sampler(EpisodeDetail.SamplerState.OK)
        d.unsupported(listOf("foreignRecorder"))
        d.episode(0); d.unreadable("telecom", 12); d.unreadable("telecom", 13); d.episode(41)
        assertEquals("episodes at +0s,+41s; unreadable: telecom@+12s; unsupported: foreignRecorder; sampler=ok", d.format())
    }

    @Test fun `nothing seen reads none and a carrier session says not started`() =
        assertEquals("episodes at none; unreadable: none; unsupported: none; sampler=not started", EpisodeDetail().format())

    @Test fun `a failed start is named and reset clears everything`() {
        val d = EpisodeDetail(); d.sampler(EpisodeDetail.SamplerState.FAILED); d.episode(3)
        assertTrue(d.format().endsWith("sampler=failed"))
        d.reset()
        assertEquals("episodes at none; unreadable: none; unsupported: none; sampler=not started", d.format())
    }

    @Test fun `the detail is bounded`() {
        val d = EpisodeDetail()
        repeat(200) { d.episode(it); d.unreadable("signal$it", it) }
        assertTrue(d.format().length <= 200)
    }

    @Test fun `the sampler feeds the detail and a failing read is logged once per session`() {
        val d = EpisodeDetail(); val logs = mutableListOf<String>(); var clock = 0L
        val s = CallEpisodeSampler(read = { throw IllegalStateException("boom") }, unreadableNames = { listOf("telecom") }, isRecording = { true },
            isCurrent = { true }, episodes = CallEpisodes(), now = { clock }, log = { logs += it }, detail = d)
        repeat(3) { clock += 1_000; s.tick() }
        assertEquals(1, logs.count { it.contains("could not read") })
        assertTrue(d.format().contains("telecom@+1s"))
    }
}
