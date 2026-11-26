package com.baba.callvault.services.recording.handoff

import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #432 (N2-030, #257, #263): the capture pipe's write end has one closer. A stop whose encoder is late asks native
 * to abandon its final flush and waits for the drain thread; nothing that native may still be writing to is closed under it.
 */
class HandoffStopOrderTest {

    private val target = HandoffReceiver.Target(FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true)

    private fun flag(): ByteBuffer = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())

    @After
    fun reset() {
        HandoffReceiver.setEncodeThreadForTest(null)
        HandoffReceiver.setDrainThreadForTest(null)
        HandoffReceiver.setActiveTeardownForTest(null)
        HandoffReceiver.abort()
    }

    @Test
    fun `a late encoder makes stop set the abandon flag, and the write ends are closed only after the drain thread exited`() {
        val never = CountDownLatch(1)
        val encoder = Thread { never.await() }.apply { isDaemon = true; start() }
        val f = flag()
        val drainExitedBeforeTeardown = AtomicBoolean(false)
        lateinit var drain: Thread
        drain = Thread {
            // Native's final flush: ends early only on the abandon flag.
            val end = System.currentTimeMillis() + 5_000
            while (f.getInt(4) == 0 && System.currentTimeMillis() < end) Thread.sleep(2)
        }.apply { isDaemon = true; start() }
        HandoffReceiver.begin(target)
        HandoffReceiver.setEncodeThreadForTest(encoder)
        HandoffReceiver.setStopFlagForTest(f)
        HandoffReceiver.setDrainThreadForTest(drain)
        HandoffReceiver.setActiveTeardownForTest { drainExitedBeforeTeardown.set(!drain.isAlive) }

        HandoffReceiver.stop(joinMs = 20, graceMs = 20)

        assertEquals("stop was asked", 1, f.getInt(0))
        assertEquals("the final flush was abandoned", 1, f.getInt(4))
        assertTrue("the teardown ran only once the drain had returned", drainExitedBeforeTeardown.get())
        never.countDown()
    }

    @Test
    fun `a drain thread that does not return leaves every native-owned write end alone`() {
        val never = CountDownLatch(1)
        val encoder = Thread { never.await() }.apply { isDaemon = true; start() }
        val drain = Thread { never.await(10, TimeUnit.SECONDS) }.apply { isDaemon = true; start() }
        val teardownRan = AtomicBoolean(false)
        HandoffReceiver.begin(target)
        HandoffReceiver.setEncodeThreadForTest(encoder)
        HandoffReceiver.setStopFlagForTest(flag())
        HandoffReceiver.setDrainThreadForTest(drain)
        HandoffReceiver.setActiveTeardownForTest { teardownRan.set(true) }

        assertFalse(HandoffReceiver.stop(joinMs = 20, graceMs = 20))

        assertFalse("closing it now would be the double close of N2-030", teardownRan.get())
        never.countDown()
    }

    @Test
    fun `the main-thread bound of stop did not grow`() {
        assertTrue(HandoffReceiver.STOP_MAIN_BOUND_MS <= 8_000L + 2_000L)
    }
}
