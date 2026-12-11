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

class CallModeWatchWindowTest {
    private class Feed(var mode: Int? = 3, var reads: Int = 0) { fun read(): Int? { reads++; return mode } }

    @Test
    fun `the block lasts only a short window after leaving call mode`() {
        val feed = Feed(3)
        val watch = CallModeWatch(feed::read, pollMs = 100)
        watch.sample(0)
        feed.mode = 0; watch.sample(5_000)
        assertTrue(watch.blocks(5_000))
        assertTrue(watch.blocks(7_999))
        assertFalse(watch.blocks(8_000))
    }

    @Test
    fun `a normal-mode app call that left call mode with its audio live is re-takeable after the window (LINE hand-back)`() {
        val feed = Feed(3)
        val watch = CallModeWatch(feed::read, pollMs = 100)
        watch.sample(0)
        feed.mode = 0
        watch.sample(10_000)
        assertTrue(watch.blocks(11_000))
        (10_100..20_000 step 100).forEach { watch.sample(it.toLong()) }
        assertFalse("mode stayed NORMAL for 10 s, the call goes on", watch.blocks(20_000))
    }

    @Test
    fun `a ring dip back into call mode clears the block at once`() {
        val feed = Feed(3)
        val watch = CallModeWatch(feed::read, pollMs = 100)
        watch.sample(0)
        feed.mode = 0; watch.sample(1_000)
        feed.mode = 3; watch.sample(2_000)
        assertFalse(watch.blocks(2_000))
    }

    @Test
    fun `a failed read backs off before asking again`() {
        val feed = Feed(null)
        val watch = CallModeWatch(feed::read, pollMs = 100, backoffMs = 1_000)
        watch.sample(0); watch.sample(500); watch.sample(900)
        assertEquals(1, feed.reads)
        watch.sample(1_000)
        assertEquals(2, feed.reads)
    }

    @Test
    fun `default poll is no faster than every 500 ms`() {
        val feed = Feed(3)
        val watch = CallModeWatch(feed::read)
        (0..499).forEach { watch.sample(it.toLong()) }
        assertEquals(1, feed.reads)
    }
}
