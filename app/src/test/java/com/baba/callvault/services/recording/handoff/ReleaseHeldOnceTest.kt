package com.baba.callvault.services.recording.handoff

import android.media.AudioRecord
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D2 (r3 §1a): `releaseHeld` is an atomic take-once, so a stop and a takeover cannot release the same record twice. */
class ReleaseHeldOnceTest {
    @After fun clear() { HandoffSource.setHeldRecordForTest(null) }

    @Test
    fun `eight threads releasing together release the record exactly once`() {
        val record = mockk<AudioRecord>(relaxed = true)
        HandoffSource.setHeldRecordForTest(record)
        val pool = Executors.newFixedThreadPool(8)
        val go = CountDownLatch(1)
        repeat(8) { pool.execute { go.await(); HandoffSource.releaseHeld() } }
        go.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        verify(exactly = 1) { record.release() }
        verify(exactly = 1) { record.stop() }
        assertFalse(HandoffSource.isHolding())
    }

    @Test
    fun `a release with nothing held does nothing`() {
        HandoffSource.setHeldRecordForTest(null)
        HandoffSource.releaseHeld()
        assertFalse(HandoffSource.isHolding())
    }
}
