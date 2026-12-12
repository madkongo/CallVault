package com.baba.callvault.server

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Review C120 / GitHub #92: a hang-up or suspend during a re-take must not leave a started microphone record. */
class RecordSlotTest {

    /** Stands in for an AudioRecord: started on creation, live until disposed. */
    private class Fake(private val live: AtomicInteger) {
        val disposed = AtomicBoolean(false)
        init { live.incrementAndGet() }
        fun dispose() { if (disposed.compareAndSet(false, true)) live.decrementAndGet() }
    }

    private val live = AtomicInteger(0)
    private fun slot() = RecordSlot<Fake> { it.dispose() }

    @Test
    fun `an allowed install makes the fresh record current and keeps it live`() {
        val slot = slot()
        val fresh = Fake(live)
        assertTrue(slot.install(fresh) { true })
        assertSame(fresh, slot.current)
        assertEquals(1, live.get())
    }

    @Test
    fun `an install after stop was requested releases the fresh record at once`() {
        val slot = slot()
        val stopRequested = AtomicBoolean(true)
        val fresh = Fake(live)
        assertFalse(slot.install(fresh) { !stopRequested.get() })
        assertNull(slot.current)
        assertTrue(fresh.disposed.get())
        assertEquals(0, live.get())
    }

    @Test
    fun `take hands over the current record once and empties the slot`() {
        val slot = slot()
        val rec = Fake(live)
        slot.install(rec) { true }
        assertSame(rec, slot.take())
        assertNull(slot.take())
        assertNull(slot.current)
    }

    @Test
    fun `stop during a re-take leaves no live record`() {
        val slot = slot()
        val stopRequested = AtomicBoolean(false)
        val old = Fake(live)
        slot.install(old) { true }

        // The feeder has opened and started a fresh record when stop() arrives.
        val fresh = Fake(live)
        stopRequested.set(true)
        slot.take()?.dispose()
        slot.install(fresh) { !stopRequested.get() }

        assertEquals(0, live.get())
    }

    @Test
    fun `stop racing a re-take over many rounds never leaves a live record`() {
        repeat(300) {
            val slot = slot()
            val stopRequested = AtomicBoolean(false)
            val old = Fake(live)
            slot.install(old) { true }
            val go = CountDownLatch(1)
            val feeder = Thread {
                go.await()
                val fresh = Fake(live)
                old.dispose() // retakeMic releases the record it replaces before handing the fresh one over
                slot.install(fresh) { !stopRequested.get() }
            }
            val stopper = Thread {
                go.await()
                stopRequested.set(true)
                slot.take()?.dispose()
            }
            feeder.start(); stopper.start()
            go.countDown()
            feeder.join(2_000); stopper.join(2_000)
            assertEquals("round $it", 0, live.get())
        }
    }

    @Test
    fun `suspend racing a re-take leaves nothing live either`() {
        repeat(300) {
            val slot = slot()
            val suspended = AtomicBoolean(false)
            val old = Fake(live)
            slot.install(old) { true }
            val go = CountDownLatch(1)
            val feeder = Thread { go.await(); val fresh = Fake(live); old.dispose(); slot.install(fresh) { !suspended.get() } }
            val suspender = Thread { go.await(); suspended.set(true); slot.take()?.dispose() }
            feeder.start(); suspender.start()
            go.countDown()
            feeder.join(2_000); suspender.join(2_000)
            assertEquals("round $it", 0, live.get())
        }
    }

    @Test
    fun `a dispose that throws does not escape the install`() {
        val slot = RecordSlot<Fake> { error("already released") }
        assertFalse(slot.install(Fake(live)) { false })
    }

    @Test
    fun `swap returns the previous record and keeps it live for the caller to release`() {
        val slot = slot()
        val old = Fake(live); slot.install(old) { true }
        val fresh = Fake(live)
        val r = slot.swap(fresh, { true })
        assertTrue(r.accepted)
        assertSame(old, r.previous)
        assertFalse("the slot must not release the previous one", old.disposed.get())
        assertSame(fresh, slot.current)
    }

    @Test
    fun `a rejected swap releases only the fresh record and leaves the previous one for its taker`() {
        val slot = slot()
        val old = Fake(live); slot.install(old) { true }
        val fresh = Fake(live)
        val r = slot.swap(fresh, { false })
        assertFalse(r.accepted)
        assertTrue(fresh.disposed.get())
        assertFalse(old.disposed.get())
        assertSame(old, slot.current)
    }

    @Test
    fun `whileLocked runs once for an accepted swap and never for a rejected one`() {
        val slot = slot()
        var ran = 0
        slot.swap(Fake(live), { true }, { ran++ })
        slot.swap(Fake(live), { false }, { ran++ })
        assertEquals(1, ran)
    }

    @Test
    fun `a record taken by stop is never one that was already released (release after install)`() {
        val rnd = java.util.Random(7)
        repeat(400) { round ->
            val slot = slot()
            val flag = AtomicBoolean(false)
            slot.install(Fake(live)) { true }
            val go = CountDownLatch(1)
            val takenWasDisposed = AtomicBoolean(false)
            val jitter = IntArray(6) { rnd.nextInt(3) }
            val feeder = Thread {
                go.await()
                val fresh = Fake(live)
                if (jitter[0] == 1) Thread.yield()
                val r = slot.swap(fresh, { !flag.get() })
                if (jitter[1] == 1) Thread.sleep(0, 50_000)
                if (r.accepted) r.previous?.dispose()
            }
            val stopper = Thread {
                go.await()
                if (jitter[2] == 1) Thread.yield()
                flag.set(true)
                if (jitter[3] == 1) Thread.sleep(0, 50_000)
                val taken = slot.take()
                if (taken != null && taken.disposed.get()) takenWasDisposed.set(true)
                taken?.dispose()
            }
            val suspender = Thread {
                go.await()
                if (jitter[4] == 1) Thread.yield()
                val taken = slot.take()
                if (taken != null && taken.disposed.get()) takenWasDisposed.set(true)
                taken?.dispose()
            }
            val ts = listOf(feeder, stopper, suspender)
            ts.forEach { it.start() }
            go.countDown()
            ts.forEach { it.join(2_000) }
            slot.take()?.dispose()
            assertFalse("round $round: stop took an already-released record", takenWasDisposed.get())
            assertEquals("round $round", 0, live.get())
        }
    }

    @Test
    fun `a throwing whileLocked hook still returns the previous record and does not throw`() {
        val slot = slot()
        val old = Fake(live); slot.install(old) { true }
        val fresh = Fake(live)
        val outcome = runCatching { slot.swap(fresh, { true }, { error("audit failed") }) }
        assertTrue("swap must not throw", outcome.isSuccess)
        val r = outcome.getOrNull()!!
        assertTrue(r.accepted)
        assertSame(old, r.previous)
        assertSame(fresh, slot.current)
        assertEquals("audit failed", r.hookError?.message)
    }
}
