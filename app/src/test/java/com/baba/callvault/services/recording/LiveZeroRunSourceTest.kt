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
        RecorderConnection.forceClear("test setup")
        BoundedCall.forgetForTest()
    }

    @After
    fun tearDown() {
        LiveCaptureZeroRun.clear()
        RecorderConnection.forceClear("test teardown")
    }

    private fun pcm(seconds: Int, amp: Int): ByteArray {
        val frames = seconds * 8_000
        val out = ByteArray(frames * 2)
        for (f in 0 until frames) { out[f * 2] = (amp and 0xFF).toByte(); out[f * 2 + 1] = (amp shr 8).toByte() }
        return out
    }

    @Test
    fun `the meter publishes the current zero run as windows close and sound resets it`() {
        val meter = CaptureLevelMeter(1, 8_000, LiveCaptureZeroRun::publish)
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
}
