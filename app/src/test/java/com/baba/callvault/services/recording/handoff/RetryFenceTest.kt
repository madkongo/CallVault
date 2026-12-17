package com.baba.callvault.services.recording.handoff

import android.os.Binder
import android.os.Bundle
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.RecorderBinderProvider
import com.baba.callvault.services.recording.CallActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.FileDescriptor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RetryFenceTest {
    private val target = HandoffReceiver.Target(FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true)
    @After fun reset() {
        HandoffReceiver.setEncodeThreadForTest(null)
        HandoffReceiver.setOnEventForTest(null)
        HandoffReceiver.abort()
    }

    @Test fun m4QueuedStopWinsDespitePositiveCallRead() {
        var reads = 0
        HandoffReceiver.begin(target, callUp = {
            reads++
            HandoffReceiver.noteStopAdmission(HandoffReceiver.currentSession)
            true
        })
        HandoffReceiver.setEncodeThreadForTest(Thread.currentThread())
        var asks = 0
        HandoffReceiver.rebuildForTest(HandoffReceiver.currentSession) {
            asks++
            val token = Binder()
            HandoffReceiver.onReceived(Binder(), null, 960, 16000, 2, token)
            HandoffReceiver.retry?.report(token, true, true)
            false
        }
        assertEquals(1, reads)
        assertEquals(1, asks)
    }

    @Test fun m5StaleModeCannotProveACarrierCall() {
        assertFalse(CallActivity.retryCallActive(false, false))
        assertFalse(CallActivity.retryCallActive(null, null))
        assertTrue(CallActivity.retryCallActive(true, null))
    }

    @Test fun m6ExportIncludesRejectionAndUnmatchedHostFacts() {
        val app = RuntimeEnvironment.getApplication()
        val provider = Robolectric.setupContentProvider(RecorderBinderProvider::class.java)
        HandoffReceiver.begin(target, onEvent = { TransportTimeline.event(app, it) })
        var asks = 0
        HandoffReceiver.rebuildForTest(HandoffReceiver.currentSession) {
            asks++
            HandoffReceiver.onReceived(Binder(), null, 960, 16000, 2, Binder())
            val ring = io.mockk.mockk<android.os.ParcelFileDescriptor>(relaxed = true)
            io.mockk.every { ring.fd } returns 42
            HandoffReceiver.onReceived(Binder(), ring, 960, 16000, 2, Binder(), sizeOf = { 0 })
            provider.call(RecorderBinderProvider.METHOD_REARM_RELEASE, null, Bundle().apply {
                putBinder("attempt", Binder())
                putBoolean("oldReleased", true)
                putBoolean("proven", false)
                putBoolean("delivered", true)
                putBoolean("refused", false)
            })
            false
        }
        val report = UsbDebuggingEvents.readForReport(app).orEmpty()
        assertTrue(report, report.contains("missing ring descriptor"))
        assertTrue(report, report.contains("invalid ring geometry"))
        assertTrue(report, report.contains("reply UNKNOWN, old released=true"))
        assertEquals(1, asks)
    }
}
