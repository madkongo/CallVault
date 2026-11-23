package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CallAppLiveProbeTest {
    private var now = 0L
    private var reads = 0
    private var answer: Boolean? = true
    private val queued = ArrayList<Runnable>()
    private val probe = CallAppLiveProbe({ reads++; answer }, minGapMs = 2_000, nowMs = { now }, run = { queued += it })

    @Test
    fun `nothing is known until the read has finished, and the caller never waits`() {
        probe.request()
        assertNull(probe.latest())
        queued.single().run()
        assertEquals(true, probe.latest())
    }

    @Test
    fun `a request while a read is running starts no second one`() {
        probe.request(); now += 5_000; probe.request()
        assertEquals(1, queued.size)
    }

    @Test
    fun `reads are spaced by the minimum gap`() {
        probe.request(); queued.removeAt(0).run()
        now += 1_999; probe.request()
        assertEquals(0, queued.size)
        now += 2; probe.request()
        assertEquals(1, queued.size)
    }

    @Test
    fun `a failing or unreadable read answers null and frees the probe`() {
        val failing = CallAppLiveProbe({ error("dump failed") }, minGapMs = 0, nowMs = { now }, run = { queued += it })
        failing.request(); queued.removeAt(0).run()
        assertNull(failing.latest())
        failing.request()
        assertEquals(1, queued.size)
    }

    @Test
    fun `a thread that cannot start frees the probe`() {
        var first = true
        val p = CallAppLiveProbe({ true }, minGapMs = 0, nowMs = { now }, run = { if (first) { first = false; error("no thread") } else queued += it })
        p.request(); p.request()
        assertEquals(1, queued.size)
    }

    @Test
    fun `an unknown answer backs off exponentially`() {
        answer = null
        val p = CallAppLiveProbe({ reads++; answer }, minGapMs = 1_000, nowMs = { now }, run = { queued += it }, maxReads = 10)
        p.request(); queued.removeAt(0).run()
        now += 1_000; p.request()
        assertEquals("the gap doubled after an unknown answer", 0, queued.size)
        now += 1_000; p.request()
        assertEquals(1, queued.size)
    }

    @Test
    fun `reads per call are capped`() {
        val p = CallAppLiveProbe({ reads++; true }, minGapMs = 0, nowMs = { now }, run = { queued += it }, maxReads = 3)
        repeat(10) { p.request(); queued.removeFirstOrNull()?.run(); now += 100_000 }
        assertEquals(3, reads)
    }
}
