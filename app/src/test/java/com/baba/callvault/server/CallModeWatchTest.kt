package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallModeWatchTest {

    private class Feed(var mode: Int? = 3, var reads: Int = 0) {
        fun read(): Int? { reads++; return mode }
    }

    @Test
    fun `leaving communication mode after having been in it is call audio ended`() {
        val feed = Feed(3)
        val watch = CallModeWatch(feed::read, pollMs = 100)
        watch.sample(0)
        assertFalse(watch.left)
        feed.mode = 0
        watch.sample(5_000)
        assertTrue(watch.left)
        assertEquals(5_000L, watch.leftAtMs)
    }

    @Test
    fun `a call that never showed a call mode never counts as ended (normal-mode VoIP calls)`() {
        val feed = Feed(0)
        val watch = CallModeWatch(feed::read, pollMs = 100)
        watch.sample(0); watch.sample(1_000); watch.sample(9_000)
        assertFalse(watch.left)
    }

    @Test
    fun `an unreadable mode is never ended`() {
        val feed = Feed(3)
        val watch = CallModeWatch(feed::read, pollMs = 100)
        watch.sample(0)
        feed.mode = null
        watch.sample(1_000)
        assertFalse(watch.left)
    }

    @Test
    fun `a throwing read is not ended and not a crash`() {
        val watch = CallModeWatch({ error("binder died") }, pollMs = 100)
        watch.sample(0)
        assertFalse(watch.left)
    }

    @Test
    fun `back in call mode clears it`() {
        val feed = Feed(3)
        val watch = CallModeWatch(feed::read, pollMs = 100)
        watch.sample(0)
        feed.mode = 0; watch.sample(1_000)
        feed.mode = 3; watch.sample(2_000)
        assertFalse(watch.left)
    }

    @Test
    fun `reads at most once per poll interval`() {
        val feed = Feed(3)
        val watch = CallModeWatch(feed::read, pollMs = 100)
        (0..99).forEach { watch.sample(it.toLong()) }
        assertEquals(1, feed.reads)
    }
}
