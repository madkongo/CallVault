package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.server.CaptureLevelMeter
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.LiveCaptureZeroRun
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #416 round 3: the real chain meter -> live zero run -> source, in process and over the recorder binder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveZeroRunSourceTest {

    @Before
    fun setUp() {
        LiveCaptureZeroRun.clear()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        BoundedCall.forgetForTest()
    }

    @After
    fun tearDown() {
        LiveCaptureZeroRun.clear()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
    }

    private fun pcm(seconds: Int, amp: Int): ByteArray {
        val frames = seconds * 8_000
        val out = ByteArray(frames * 2)
        for (f in 0 until frames) { out[f * 2] = (amp and 0xFF).toByte(); out[f * 2 + 1] = (amp shr 8).toByte() }
        return out
    }

    @Test
    fun `the meter publishes the current zero run as windows close and sound resets it`() {
        val session = LiveCaptureZeroRun.begin()
        val meter = CaptureLevelMeter(1, 8_000, session::publish)
        meter.accept(pcm(1, 3_000), 16_000)
        meter.accept(pcm(7, 0), 112_000)
        assertEquals(7_000L, LiveZeroRunSource.read())
        meter.accept(pcm(1, 3_000), 16_000)
        assertEquals(0L, LiveZeroRunSource.read())
    }

    @Test
    fun `with no capture publishing, the recorder is asked over the binder`() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.liveZeroRunMs() } returns 8_000L
        RecorderConnection.onBinderReceived(recorder)
        assertEquals(8_000L, LiveZeroRunSource.read())
    }

    @Test
    fun `no recorder and nothing local is no capture, a recorder that throws is unsupported, a dead one is not`() {
        assertEquals(LiveCaptureZeroRun.NONE, LiveZeroRunSource.read())
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.liveZeroRunMs() } throws IllegalStateException("Unknown transaction")
        RecorderConnection.onBinderReceived(recorder)
        assertEquals(LiveCaptureZeroRun.UNSUPPORTED, LiveZeroRunSource.read())
        BoundedCall.forgetForTest()
        every { recorder.liveZeroRunMs() } throws android.os.DeadObjectException()
        assertEquals(LiveCaptureZeroRun.NONE, LiveZeroRunSource.read())
    }

    private fun stereo(seconds: Int, a: Int, b: Int): ByteArray {
        val frames = seconds * 8_000
        val out = ByteArray(frames * 4)
        for (f in 0 until frames) {
            out[f * 4] = (a and 0xFF).toByte(); out[f * 4 + 1] = (a shr 8).toByte()
            out[f * 4 + 2] = (b and 0xFF).toByte(); out[f * 4 + 3] = (b shr 8).toByte()
        }
        return out
    }

    @Test
    fun `path 14, a late encoder of the last call cannot drive the next call's probes`() {
        // Call A's late encoder keeps feeding its meter after call B's capture began.
        val sessionA = LiveCaptureZeroRun.begin()
        val late = CaptureLevelMeter(1, 8_000, sessionA::publish)
        late.accept(pcm(1, 3_000), 16_000)
        late.accept(pcm(9, 0), 144_000)
        assertEquals(9_000L, LiveZeroRunSource.read())

        LiveCaptureZeroRun.begin() // call B starts
        assertEquals("B has published nothing yet: a stale session reads NONE", LiveCaptureZeroRun.NONE, LiveZeroRunSource.read())

        late.accept(pcm(5, 0), 80_000) // A's encoder is still going
        assertEquals("A's zeros are not B's", LiveCaptureZeroRun.NONE, LiveZeroRunSource.read())
        assertEquals(LiveCaptureZeroRun.NONE, LiveCaptureZeroRun.readAny())
    }

    @Test
    fun `the current session's own run is read`() {
        LiveCaptureZeroRun.begin()
        val b = LiveCaptureZeroRun.begin()
        val meter = CaptureLevelMeter(1, 8_000, b::publish)
        meter.accept(pcm(1, 3_000), 16_000)
        meter.accept(pcm(3, 0), 48_000)
        assertEquals(3_000L, LiveZeroRunSource.read())
    }

    @Test
    fun `the any-channel run follows one channel being zero while the other talks, the all-channel run does not`() {
        val session = LiveCaptureZeroRun.begin()
        val meter = CaptureLevelMeter(2, 8_000, session::publish, session::publishAny)
        meter.accept(stereo(1, 3_000, 3_000), 32_000)
        meter.accept(stereo(4, 0, 3_000), 128_000) // the own side went to zeros
        assertEquals(4_000L, LiveCaptureZeroRun.readAny())
        assertEquals(0L, LiveCaptureZeroRun.read())
        meter.accept(stereo(1, 3_000, 3_000), 32_000)
        assertEquals(0L, LiveCaptureZeroRun.readAny())
    }

    @Test
    fun `the any-channel run is read from the recorder over the binder when nothing is local`() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.liveAnyChannelZeroRunMs() } returns 3_500L
        RecorderConnection.onBinderReceived(recorder)
        assertEquals(3_500L, LiveZeroRunSource.readAny())
    }

    @Test
    fun `an older recorder without the any-channel getter reads as no information, never as a zero run`() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.liveAnyChannelZeroRunMs() } throws IllegalStateException("Unknown transaction")
        RecorderConnection.onBinderReceived(recorder)
        assertEquals(LiveCaptureZeroRun.UNSUPPORTED, LiveZeroRunSource.readAny())
    }

    @Test
    fun `both runs come from one local read when this process runs the capture`() {
        val session = LiveCaptureZeroRun.begin()
        val meter = CaptureLevelMeter(2, 8_000, session::publish, session::publishAny)
        meter.accept(stereo(1, 3_000, 3_000), 32_000)
        meter.accept(stereo(3, 0, 3_000), 96_000)
        assertEquals(0L to 3_000L, LiveZeroRunSource.readBoth())
    }

    @Test
    fun `both runs cross the binder in ONE transaction`() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.liveZeroRunsMs() } returns longArrayOf(8_000L, 3_500L)
        RecorderConnection.onBinderReceived(recorder)
        assertEquals(8_000L to 3_500L, LiveZeroRunSource.readBoth())
        io.mockk.verify(exactly = 1) { recorder.liveZeroRunsMs() }
        io.mockk.verify(exactly = 0) { recorder.liveZeroRunMs() }
        io.mockk.verify(exactly = 0) { recorder.liveAnyChannelZeroRunMs() }
    }

    @Test
    fun `an older recorder without the pair method is asked with the two old ones`() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.liveZeroRunsMs() } throws IllegalStateException("Unknown transaction")
        every { recorder.liveZeroRunMs() } returns 8_000L
        every { recorder.liveAnyChannelZeroRunMs() } returns 3_500L
        RecorderConnection.onBinderReceived(recorder)
        assertEquals(8_000L to 3_500L, LiveZeroRunSource.readBoth())
    }

    @Test
    fun `a recorder with only the first getter gives the all-channel run and no any-channel run`() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.liveZeroRunsMs() } throws IllegalStateException("Unknown transaction")
        every { recorder.liveZeroRunMs() } returns 8_000L
        every { recorder.liveAnyChannelZeroRunMs() } throws IllegalStateException("Unknown transaction")
        RecorderConnection.onBinderReceived(recorder)
        assertEquals(8_000L to LiveCaptureZeroRun.UNSUPPORTED, LiveZeroRunSource.readBoth())
    }

    @Test
    fun `no recorder and no local capture is no capture on both runs`() {
        assertEquals(LiveCaptureZeroRun.NONE to LiveCaptureZeroRun.NONE, LiveZeroRunSource.readBoth())
    }

    @Test
    fun `a pair answer with fewer than two values is an older recorder, and the single getters are used`() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.liveZeroRunsMs() } returns longArrayOf()
        every { recorder.liveZeroRunMs() } returns 8_000L
        every { recorder.liveAnyChannelZeroRunMs() } returns 3_500L
        RecorderConnection.onBinderReceived(recorder)
        assertEquals(8_000L to 3_500L, LiveZeroRunSource.readBoth())
    }

    @Test
    fun `a recorder that failed the pair call is not asked it again on later ticks`() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.liveZeroRunsMs() } throws IllegalStateException("Unknown transaction")
        every { recorder.liveZeroRunMs() } returns 8_000L
        every { recorder.liveAnyChannelZeroRunMs() } returns 3_500L
        RecorderConnection.onBinderReceived(recorder)
        repeat(5) { assertEquals(8_000L to 3_500L, LiveZeroRunSource.readBoth()); BoundedCall.forgetForTest() }
        io.mockk.verify(exactly = 1) { recorder.liveZeroRunsMs() }
    }

    @Test
    fun `a new recorder is asked the pair call again`() {
        val first = mockk<IRecorderService>(relaxed = true)
        every { first.asBinder().isBinderAlive } returns true
        every { first.liveZeroRunsMs() } returns longArrayOf()
        RecorderConnection.onBinderReceived(first)
        LiveZeroRunSource.readBoth()
        val second = mockk<IRecorderService>(relaxed = true)
        every { second.asBinder().isBinderAlive } returns true
        every { second.liveZeroRunsMs() } returns longArrayOf(1_000L, 2_000L)
        RecorderConnection.onBinderReceived(second)
        BoundedCall.forgetForTest()
        assertEquals(1_000L to 2_000L, LiveZeroRunSource.readBoth())
    }
}
