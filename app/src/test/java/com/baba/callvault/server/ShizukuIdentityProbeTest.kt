package com.baba.callvault.server

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The identity read must not pile up threads behind a binder call that cannot be interrupted (#413 review). */
class ShizukuIdentityProbeTest {

    /** A binder call cannot be interrupted; neither can this. */
    private fun awaitUninterruptibly(latch: CountDownLatch) {
        while (latch.count > 0) {
            try { latch.await() } catch (_: InterruptedException) { /* a stuck binder call ignores it */ }
        }
    }

    @Test
    fun `a read that returns gives its text`() {
        val probe = ShizukuIdentityProbe(timeoutMs = 1_000) { "uid=2000 version=13" }
        assertEquals("uid=2000 version=13", probe.read())
    }

    @Test
    fun `a stuck read times out once and later calls do not start another while it is still stuck`() {
        val started = AtomicInteger(0)
        val release = CountDownLatch(1)
        val probe = ShizukuIdentityProbe(timeoutMs = 50) { started.incrementAndGet(); awaitUninterruptibly(release); "late" }
        try {
            assertTrue(probe.read().contains("no answer within"))
            repeat(3) { assertEquals("identity read still busy", probe.read()) }
            assertEquals(1, started.get())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `once the stuck read finishes the next call reads again`() {
        val release = CountDownLatch(1)
        var first = true
        val probe = ShizukuIdentityProbe(timeoutMs = 50) { if (first) { first = false; awaitUninterruptibly(release) }; "ok" }
        assertTrue(probe.read().contains("no answer within"))
        release.countDown()
        Thread.sleep(200)
        assertEquals("ok", probe.read())
    }

    @Test
    fun `a read that throws is spelled out`() {
        val probe = ShizukuIdentityProbe(timeoutMs = 1_000) { throw IllegalStateException("binder died") }
        assertTrue(probe.read().contains("binder died"))
    }
}
