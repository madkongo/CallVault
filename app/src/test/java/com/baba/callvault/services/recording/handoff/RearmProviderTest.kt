package com.baba.callvault.services.recording.handoff

import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.baba.callvault.server.BinderContainer
import com.baba.callvault.server.BinderDelivery
import com.baba.callvault.server.ProofResult
import com.baba.callvault.server.RecorderBinderProvider
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RearmProviderTest {
    @Test fun m1RejectedDeliveryThenAcceptedRingStaysInOneSession() {
        val provider = Robolectric.setupContentProvider(RecorderBinderProvider::class.java)
        val dir = kotlin.io.path.createTempDirectory().toFile()
        val file = File(dir, "call")
        try {
            file.outputStream().use { stream ->
                stream.write(1)
                val target = HandoffReceiver.Target(stream.fd, "audio/mp4a-latm", 0, 64_000, true)
                HandoffReceiver.begin(target, stagingFile = file, callUp = { true })
                val session = HandoffReceiver.currentSession
                HandoffReceiver.setEncodeThreadForTest(Thread.currentThread())
                var opens = 0
                val collected = HandoffReceiver.rebuildForTest(session) {
                    opens++
                    if (opens == 1) {
                        val report = RearmReport()
                        val delivery = Bundle().apply {
                            putParcelable(RecorderBinderProvider.EXTRA_BINDER, BinderContainer(Binder()))
                            putBinder("attempt", report.token)
                        }
                        report.reply = BinderDelivery.handoffReplyOf(provider.call(RecorderBinderProvider.METHOD_SEND_HANDOFF, null, delivery))
                        report.previousSession = 1
                        report.replacementSession = 2
                        report.oldReleased = true
                        report.replacementReleased = true
                        report.finish({ ProofResult.Proven }) { token, old, proven ->
                            provider.call(RecorderBinderProvider.METHOD_REARM_RELEASE, null, Bundle().apply {
                                putBinder("attempt", token)
                                putBoolean("oldReleased", old)
                                putBoolean("proven", proven)
                            })
                        }
                        false
                    } else {
                        val ring = mockk<ParcelFileDescriptor>(relaxed = true)
                        every { ring.fd } returns 42
                        HandoffReceiver.onReceived(Binder(), ring, 1024, 16000, 2, sizeOf = { 8192 })
                    }
                }
                assertTrue(collected)
                assertEquals(2, opens)
                assertEquals(session, HandoffReceiver.currentSession)
                assertSame(Thread.currentThread(), HandoffReceiver.encoderThreadIfAlive())
                stream.write(2)
            }
            assertEquals(listOf(file), dir.listFiles()?.toList())
            assertArrayEquals(byteArrayOf(1, 2), file.readBytes())
        } finally {
            HandoffReceiver.setEncodeThreadForTest(null)
            HandoffReceiver.abort()
            file.delete()
            dir.delete()
        }
    }
}
