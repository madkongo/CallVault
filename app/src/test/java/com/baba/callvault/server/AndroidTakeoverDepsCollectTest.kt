package com.baba.callvault.server

import android.media.AudioRecord
import android.os.Binder
import com.baba.callvault.services.recording.handoff.HandoffSource
import io.mockk.mockk
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G02-D2 fix review H1: only the takeover's own step waits for the proxy collection. A normal stop or destroy (same `releaseHeld`) must never run a
 * gc + finalization pass on the recorder's binder thread, and the app waits for that call without a limit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidTakeoverDepsCollectTest {
    private val entered = CountDownLatch(1)
    private val gate = CountDownLatch(1)

    @After fun clear() {
        gate.countDown()
        HandoffSource.setHeldRecordForTest(null); HandoffSource.setHeldBinderForTest(null)
        HandoffSource.collector = { com.baba.callvault.services.recording.handoff.ProxyCollector.collect(it) }
    }

    private fun deps() = AndroidTakeoverDeps(isRecordingNow = { false }, hasVoipNow = { false }, proof = { _, _ -> ProofResult.Proven })

    private fun arm() {
        HandoffSource.setHeldRecordForTest(mockk<AudioRecord>(relaxed = true))
        HandoffSource.setHeldBinderForTest(Binder())
        HandoffSource.collector = { _: WeakReference<*> -> entered.countDown(); gate.await(10, TimeUnit.SECONDS); true }
    }

    @Test
    fun `a normal release returns while a collection would still be running`() {
        arm()
        val t = thread(isDaemon = true) { deps().releaseHeld() }
        t.join(3_000)
        assertFalse("a stop or destroy waited for a collection on the caller's thread", t.isAlive)
    }

    @Test
    fun `the takeover's release waits for the collection before it returns`() {
        arm()
        val t = thread(isDaemon = true) { deps().releaseHeldForProof() }
        assertTrue("the collection never ran on the takeover's thread", entered.await(3, TimeUnit.SECONDS))
        assertTrue("it returned before the collection finished", t.isAlive)
        gate.countDown()
        t.join(3_000)
        assertFalse(t.isAlive)
    }
}
