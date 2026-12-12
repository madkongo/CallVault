package com.baba.callvault.services.recording.handoff

import com.baba.callvault.server.DebugFaults
import java.io.FileDescriptor
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #432 (N2-006, #266): the handoff encoder is opened before the capture is called live. One that will not open
 * leaves nothing live, starts no drain, and says so on the always-on timeline; the engine then records through the recorder.
 * Driven through the real start path with the real debug fault hook (enc_open_throw).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoffPrepareTest {

    private val target = HandoffReceiver.Target(FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true)
    private val geometry = HandoffGeometry.of(frameCount = 3840, sampleRate = 48_000, channels = 2, cblkSize = 65_536)

    @After
    fun reset() {
        DebugFaults.readForTest = null
        HandoffReceiver.setOnEventForTest(null)
        HandoffReceiver.abort()
    }

    @Test
    fun `an encoder that will not open is never live, starts no drain, and the timeline says why`() {
        DebugFaults.readForTest = { "enc_open_throw" }
        val lines = mutableListOf<String>()
        HandoffReceiver.begin(target, onEvent = { lines += it.render() })

        val started = HandoffReceiver.startCaptureForTest(target, geometry)

        assertFalse(started)
        assertFalse(HandoffReceiver.isLive)
        assertTrue(lines.any { it.contains("encoder would not open") && it.contains("records through the recorder") })
        assertFalse("no message text in the always-on line", lines.any { it.contains("debug fault") })
    }

    @Test
    fun `an encoder open that hangs is a refusal at the bound, and the late open never becomes a second writer`() {
        DebugFaults.readForTest = { "enc_open_stall=3000" }
        HandoffReceiver.prepareBoundMsForTest = 200L
        try {
            HandoffReceiver.begin(target)
            val t0 = System.nanoTime()
            val started = HandoffReceiver.startCaptureForTest(target, geometry)
            val ms = (System.nanoTime() - t0) / 1_000_000L
            assertFalse(started)
            assertFalse(HandoffReceiver.isLive)
            assertTrue("bounded: $ms ms", ms < 1_500L)
            assertTrue(HandoffEncoder.lastAbandonedForTest)
        } finally {
            HandoffReceiver.prepareBoundMsForTest = null
        }
    }
}
