package com.baba.callvault.services.recording.handoff

import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #432 round 3, N2: a dropped tail belongs to its session, and an unknown one is never read as 0. */
class DroppedTailSessionTest {
    private val target = HandoffReceiver.Target(FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true)

    @After fun reset() { HandoffReceiver.setDrainThreadForTest(null); HandoffReceiver.setEncodeThreadForTest(null); HandoffReceiver.abort() }

    @Test
    fun `a late value of an earlier session never reaches the next one`() {
        HandoffReceiver.begin(target)
        val first = HandoffReceiver.currentSession
        HandoffReceiver.begin(target)
        HandoffReceiver.noteDroppedTailForTest(first, 3_000L)
        HandoffReceiver.noteDroppedTailForTest(HandoffReceiver.currentSession, 0L) // its own drain reported, nothing dropped
        assertEquals(0L, HandoffReceiver.takeDroppedTailMs(HandoffReceiver.currentSession))
        assertEquals(3_000L, HandoffReceiver.takeDroppedTailMs(first))
    }

    @Test
    fun `a drain that has not returned when the stop ends leaves the dropped tail unknown, not 0`() {
        val never = CountDownLatch(1)
        HandoffReceiver.begin(target)
        val s = HandoffReceiver.currentSession
        HandoffReceiver.setDrainThreadForTest(Thread { never.await() }.apply { isDaemon = true; start() })
        HandoffReceiver.drainJoinMsForTest = 50L
        try {
            HandoffReceiver.stop(joinMs = 10)
            assertEquals(HandoffReceiver.DROPPED_TAIL_UNKNOWN, HandoffReceiver.takeDroppedTailMs(s))
        } finally {
            HandoffReceiver.drainJoinMsForTest = null
            never.countDown()
        }
    }

    @Test
    fun `a drain whose thread reference is already cleared is waited for, briefly, instead of reading unknown`() {
        HandoffReceiver.begin(target)
        val s = HandoffReceiver.currentSession
        HandoffReceiver.setDrainThreadForTest(null)
        HandoffReceiver.markDrainStartedForTest(s) // its drain ran; its thread reference was cleared before the stop
        Thread { Thread.sleep(150); HandoffReceiver.noteDroppedTailForTest(s, 0L) }.apply { isDaemon = true; start() }
        HandoffReceiver.stop(joinMs = 10)
        assertEquals(0L, HandoffReceiver.takeDroppedTailMs(s))
    }
}
