/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** W3-G13 §3.2, §16.2, §17.4: who may call the recorder. */
class RecorderClientPolicyTest {

    private val app = "com.baba.callvault"
    private val pool = Executors.newSingleThreadExecutor()

    @After fun tearDown() { pool.shutdownNow() }

    private fun policy(boundMs: Long = 500, reads: (Int) -> Array<String>?) =
        RecorderClientPolicy(app, reads, { pool }, boundMs)

    @Test fun `root is always served`() = assertEquals(RecorderClientPolicy.Decision.DISPATCH, policy { null }.decide(0))

    @Test fun `a known app id serves its uid in every user and refuses any other`() {
        val p = policy { null }
        p.learn(10234)
        assertEquals(RecorderClientPolicy.Decision.DISPATCH, p.decide(10234))
        assertEquals("a work profile", RecorderClientPolicy.Decision.DISPATCH, p.decide(1_010_234))
        assertEquals(RecorderClientPolicy.Decision.NOT_CALLVAULT, p.decide(2000))
        assertEquals(RecorderClientPolicy.Decision.NOT_CALLVAULT, p.decide(10235))
    }

    @Test fun `an unknown app id learns it from the uid that owns our package`() {
        val p = policy { arrayOf(app) }
        assertEquals(RecorderClientPolicy.Decision.DISPATCH, p.decide(10234))
        assertEquals(10234, p.knownAppId)
    }

    @Test fun `an unknown app id refuses a uid that is readable and does not own our package, and remembers the proof`() {
        var reads = 0
        val p = policy { reads++; arrayOf("com.other") }
        assertEquals(RecorderClientPolicy.Decision.NOT_CALLVAULT, p.decide(10300))
        assertEquals(RecorderClientPolicy.Decision.NOT_CALLVAULT, p.decide(10300))
        assertEquals("cached", 1, reads)
        assertNull(p.knownAppId)
    }

    @Test fun `an unreadable answer serves the caller and is not cached`() {
        var reads = 0
        val p = policy { reads++; null }
        assertEquals(RecorderClientPolicy.Decision.DISPATCH, p.decide(10234))
        assertEquals(RecorderClientPolicy.Decision.DISPATCH, p.decide(10234))
        assertEquals("asked again each time", 2, reads)
        assertTrue(p.unreadableAllowed)
        val empty = policy { emptyArray() }
        assertEquals(RecorderClientPolicy.Decision.DISPATCH, empty.decide(10234))
        val throwing = policy { error("no") }
        assertEquals(RecorderClientPolicy.Decision.DISPATCH, throwing.decide(10234))
    }

    @Test fun `no answer within the bound refuses as timed out and the late read caches its proof`() {
        val gate = CountDownLatch(1)
        val p = policy(50) { gate.await(); arrayOf(app) }
        assertEquals(RecorderClientPolicy.Decision.TIMED_OUT, p.decide(10234))
        gate.countDown()
        Thread.sleep(150)
        assertEquals("the pending read landed, so the retry is served", RecorderClientPolicy.Decision.DISPATCH, p.decide(10234))
    }

    @Test fun `a second call of the same uid while its read is pending shares that read, so a foreign caller cannot fill the queue`() {
        val gate = CountDownLatch(1)
        val submitted = java.util.concurrent.atomic.AtomicInteger()
        val counting = object : java.util.concurrent.AbstractExecutorService() {
            override fun execute(command: Runnable) { submitted.incrementAndGet(); pool.execute(command) }
            override fun shutdown() = pool.shutdown()
            override fun shutdownNow(): MutableList<Runnable> = pool.shutdownNow()
            override fun isShutdown() = pool.isShutdown
            override fun isTerminated() = pool.isTerminated
            override fun awaitTermination(timeout: Long, unit: java.util.concurrent.TimeUnit) = pool.awaitTermination(timeout, unit)
        }
        val p = RecorderClientPolicy(app, { gate.await(); arrayOf(app) }, { counting }, 30)
        repeat(5) { assertEquals(RecorderClientPolicy.Decision.TIMED_OUT, p.decide(10234)) }
        assertEquals("one queued read for the uid, however many calls", 1, submitted.get())
        assertEquals("another uid has its own", RecorderClientPolicy.Decision.TIMED_OUT, p.decide(10235))
        assertEquals(2, submitted.get())
        gate.countDown()
    }

    @Test fun `a stop is served when the identity read timed out, any other call is still refused (a mic must never keep recording after the call)`() {
        val gate = CountDownLatch(1)
        val p = policy(30) { gate.await(); arrayOf(app) }
        assertEquals(RecorderClientPolicy.Decision.DISPATCH, p.decide(10234, servesOnTimeout = true))
        assertEquals(RecorderClientPolicy.Decision.TIMED_OUT, p.decide(10234))
        gate.countDown()
    }

    @Test fun `a stop of a uid that is proven foreign is still refused`() {
        val p = policy { arrayOf("com.other") }
        assertEquals(RecorderClientPolicy.Decision.NOT_CALLVAULT, p.decide(10300, servesOnTimeout = true))
    }

    @Test fun `only the AIDL transaction codes are checked`() {
        assertTrue(RecorderTransactionRange.isAidl(1))
        assertTrue(RecorderTransactionRange.isAidl(0x00ffffff))
        assertFalse("interface", RecorderTransactionRange.isAidl(0x5f4e5446))
        assertFalse("dump", RecorderTransactionRange.isAidl(0x5f444d50))
        assertFalse("shell command", RecorderTransactionRange.isAidl(0x5f434d44))
    }

    @Test fun `the identity retry asks once more on a timeout and only on a timeout`() {
        var calls = 0
        val out = RecorderIdentityRetry.call(sleep = {}) { calls++; if (calls == 1) throw SecurityException(RecorderClientPolicy.TIMED_OUT_MESSAGE) else "ok" }
        assertEquals("ok", out); assertEquals(2, calls)
        calls = 0
        try { RecorderIdentityRetry.call(sleep = {}) { calls++; throw SecurityException(RecorderClientPolicy.TIMED_OUT_MESSAGE) } } catch (e: SecurityException) { assertTrue(RecorderIdentityRetry.isTimeout(e)) }
        assertEquals("a second timeout fails", 2, calls)
        calls = 0
        try { RecorderIdentityRetry.call(sleep = {}) { calls++; throw SecurityException(RecorderClientPolicy.REFUSED_MESSAGE) } } catch (_: SecurityException) { }
        assertEquals("a refusal is not retried", 1, calls)
    }
}
