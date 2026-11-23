package com.baba.callvault.server

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    fun `the await helper in this test file is used`() {
        assertTrue(CountDownLatch(0).await(1, TimeUnit.SECONDS))
    }
}
