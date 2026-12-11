package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicMuteWatchTest {

    private class Feed(var value: Boolean? = false, var reads: Int = 0) {
        fun read(): Boolean? { reads++; return value }
    }

    @Test
    fun `reports muted while the system mic is muted and clears on unmute`() {
        val feed = Feed()
        val watch = MicMuteWatch(feed::read, pollMs = 100)
        assertFalse(watch.sample(0))
        feed.value = true
        assertTrue(watch.sample(200))
        feed.value = false
        assertFalse(watch.sample(400))
    }

    @Test
    fun `reads at most once per poll interval`() {
        val feed = Feed()
        val watch = MicMuteWatch(feed::read, pollMs = 100)
        (0..99).forEach { watch.sample(it.toLong()) }
        assertEquals(1, feed.reads)
        watch.sample(100)
        assertEquals(2, feed.reads)
    }

    @Test
    fun `counts spells and total muted time`() {
        val feed = Feed()
        val watch = MicMuteWatch(feed::read, pollMs = 100)
        watch.sample(0)
        feed.value = true; watch.sample(1_000)
        feed.value = false; watch.sample(4_000)
        feed.value = true; watch.sample(5_000)
        feed.value = false; watch.sample(7_000)
        assertEquals(2, watch.spells)
        assertEquals(5_000L, watch.totalMutedMs)
    }

    @Test
    fun `an unreadable state means not muted, so behaviour stays as before, and says why once`() {
        val feed = Feed(value = null)
        val watch = MicMuteWatch(feed::read, pollMs = 100)
        assertFalse(watch.sample(0))
        assertFalse(watch.sample(500))
        assertFalse(watch.readable)
        val text = watch.diagnostics(retakesAvoided = 0)
        assertEquals(1, Regex("unreadable").findAll(text).count())
    }

    @Test
    fun `a read that throws is unreadable, not a crash`() {
        val watch = MicMuteWatch({ error("binder died") }, pollMs = 100)
        assertFalse(watch.sample(0))
        assertFalse(watch.readable)
    }

    @Test
    fun `a clean call with no mute says nothing`() {
        val watch = MicMuteWatch({ false }, pollMs = 100)
        watch.sample(0); watch.sample(500)
        assertEquals("", watch.diagnostics(0))
    }

    @Test
    fun `diagnostics carry the always-on line formats`() {
        val feed = Feed()
        val watch = MicMuteWatch(feed::read, pollMs = 100)
        watch.sample(0)
        feed.value = true; watch.sample(11_000)
        feed.value = false; watch.sample(22_000)
        assertEquals(
            "VoIP system mic mute turned on at 11000ms\n" +
                "VoIP mic unmuted at 22000ms after 11000ms\n" +
                "VoIP mic mute summary: spells=1 mutedMs=11000 retakesAvoided=29",
            watch.diagnostics(retakesAvoided = 29),
        )
    }

    @Test
    fun `a spell still open at the end is counted up to the last sample`() {
        val feed = Feed()
        val watch = MicMuteWatch(feed::read, pollMs = 100)
        watch.sample(0)
        feed.value = true; watch.sample(1_000)
        watch.sample(3_000)
        assertTrue(watch.diagnostics(0).contains("mutedMs=2000"))
        assertTrue(watch.diagnostics(0).contains("spells=1"))
    }

    @Test
    fun `lists at most a handful of spells but counts them all`() {
        val feed = Feed()
        val watch = MicMuteWatch(feed::read, pollMs = 10)
        var t = 0L
        repeat(30) {
            feed.value = true; watch.sample(t); t += 100
            feed.value = false; watch.sample(t); t += 100
        }
        assertEquals(30, watch.spells)
        val lines = watch.diagnostics(0).lines()
        assertTrue(lines.size <= MicMuteWatch.MAX_LISTED_LINES + 1)
        assertTrue(lines.last().contains("spells=30"))
    }
}

class MicMuteWatchRecoveryTest {
    private var value: Boolean? = false
    private var reads = 0
    private fun read(): Boolean? { reads++; return value }

    @Test
    fun `a transient failure recovers and the state is readable again`() {
        val watch = MicMuteWatch(::read, pollMs = 100, backoffMs = 1_000)
        value = null; watch.sample(0)
        assertFalse(watch.readable)
        value = true; watch.sample(1_000)
        assertTrue(watch.readable)
        assertTrue(watch.muted)
    }

    @Test
    fun `the unreadable note is still said once across two failure episodes`() {
        val watch = MicMuteWatch(::read, pollMs = 100, backoffMs = 100)
        value = null; watch.sample(0)
        value = false; watch.sample(200)
        value = null; watch.sample(400)
        assertEquals(1, Regex("unreadable").findAll(watch.diagnostics(0)).count())
    }

    @Test
    fun `a failed read backs off before asking again`() {
        val watch = MicMuteWatch(::read, pollMs = 100, backoffMs = 1_000)
        value = null
        watch.sample(0); watch.sample(300); watch.sample(900)
        assertEquals(1, reads)
        watch.sample(1_000)
        assertEquals(2, reads)
    }

    @Test
    fun `a mute already on at capture start is called out as suspect`() {
        val watch = MicMuteWatch(::read, pollMs = 100)
        value = true; watch.sample(0)
        assertTrue(watch.diagnostics(0).contains("already on at capture start"))
    }

    @Test
    fun `a mute that begins later is not called suspect`() {
        val watch = MicMuteWatch(::read, pollMs = 100)
        watch.sample(0)
        value = true; watch.sample(5_000)
        assertFalse(watch.diagnostics(0).contains("already on"))
    }

    @Test
    fun `the verdict lines are picked out of the capture health text`() {
        val health = listOf(
            "VoIP sync summary", "VoIP system mic mute turned on at 100ms",
            "VoIP stale mute verdict: the mute was already on", "VoIP mute began during the call and our mic reads zeros",
            "VoIP stale mute: 3 re-takes already made", "VoIP mic mute summary: spells=1",
        ).joinToString("\n")
        val lines = MicMuteWatch.verdictLinesIn(health)
        assertEquals(3, lines.size)
        assertTrue(lines.all { it.startsWith("VoIP stale mute") || it.startsWith("VoIP mute began during the call") })
        assertEquals(emptyList<String>(), MicMuteWatch.verdictLinesIn(null))
    }
}
