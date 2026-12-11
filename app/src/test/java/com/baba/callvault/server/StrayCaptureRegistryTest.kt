/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StrayCaptureRegistryTest {

    private class Fake(
        override val label: String,
        override val sessionId: Int,
        var started: Boolean = false,
        var released: Boolean = false,
        private val failOnStop: Boolean = false,
    ) : CaptureHandle {
        val calls = mutableListOf<String>()
        override fun isReleased() = released
        override fun isStarted() = started
        override fun stop() { calls += "stop"; if (failOnStop) throw IllegalStateException("stop refused"); started = false }
        override fun release() { calls += "release"; released = true }
    }

    @Test
    fun a_registered_capture_is_live_until_it_is_released() {
        val reg = StrayCaptureRegistry()
        val a = Fake("mic", 11)
        reg.register(a)
        assertEquals(setOf(11), reg.liveSessionIds())
        a.released = true
        assertEquals(emptySet<Int>(), reg.liveSessionIds())
    }

    @Test
    fun release_all_stops_then_releases_every_live_capture() {
        val reg = StrayCaptureRegistry()
        val a = Fake("direct", 1, started = true)
        val b = Fake("sink", 2, started = false)
        reg.register(a); reg.register(b)
        val out = reg.releaseAll()
        assertEquals(listOf("stop", "release"), a.calls)
        assertEquals(listOf("stop", "release"), b.calls)
        assertEquals(listOf("direct" to true, "sink" to false), out.map { it.label to it.wasStarted })
        assertTrue(out.all { it.error == null })
        assertEquals(emptySet<Int>(), reg.liveSessionIds())
    }

    @Test
    fun an_already_released_capture_is_left_alone() {
        val reg = StrayCaptureRegistry()
        val a = Fake("mic", 5, released = true)
        reg.register(a)
        assertEquals(emptyList<ReleasedCapture>(), reg.releaseAll())
        assertEquals(emptyList<String>(), a.calls)
    }

    @Test
    fun a_failing_stop_is_reported_and_release_is_still_tried_and_the_others_still_run() {
        val reg = StrayCaptureRegistry()
        val bad = Fake("bad", 1, started = true, failOnStop = true)
        val good = Fake("good", 2, started = true)
        reg.register(bad); reg.register(good)
        val out = reg.releaseAll()
        assertEquals(listOf("stop", "release"), bad.calls)
        assertEquals(listOf("stop", "release"), good.calls)
        assertEquals("IllegalStateException: stop refused", out.first { it.label == "bad" }.error)
        assertNull(out.first { it.label == "good" }.error)
    }

    @Test
    fun release_all_twice_does_nothing_the_second_time() {
        val reg = StrayCaptureRegistry()
        val a = Fake("mic", 1, started = true)
        reg.register(a)
        reg.releaseAll()
        assertEquals(emptyList<ReleasedCapture>(), reg.releaseAll())
        assertEquals(listOf("stop", "release"), a.calls)
    }

    @Test
    fun released_captures_do_not_pile_up_in_the_registry() {
        val reg = StrayCaptureRegistry()
        repeat(1000) { reg.register(Fake("c$it", it, released = true)) }
        reg.register(Fake("live", 5000))
        assertEquals(setOf(5000), reg.liveSessionIds())
        assertTrue(reg.sizeForTest() <= 1)
    }

    @Test
    fun a_capture_its_owner_released_leaves_the_registry_at_the_next_look() {
        val reg = StrayCaptureRegistry()
        val a = Fake("mic", 1, started = true)
        reg.register(a)
        a.released = true // the normal path: the owner stopped and released it
        assertEquals(0, reg.sizeForTest())
    }

    @Test
    fun a_started_capture_whose_owner_dropped_it_is_still_held_and_can_be_stopped() {
        // Strong references on purpose: a weak one would let the finalizer release the record WITHOUT stop(), which is the
        // shape of the microphone-op leak itself.
        val reg = StrayCaptureRegistry()
        var dropped: Fake? = Fake("leaked", 9, started = true)
        val weak = java.lang.ref.WeakReference(dropped)
        reg.register(dropped!!)
        dropped = null
        System.gc()
        val still = weak.get()
        assertTrue("the registry kept it", still != null)
        reg.releaseAll()
        assertEquals(listOf("stop", "release"), still!!.calls)
    }
}
