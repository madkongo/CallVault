package com.baba.callvault.services.recording.handoff

import android.os.Binder
import android.os.ParcelFileDescriptor
import java.io.FileDescriptor
import java.lang.ref.WeakReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G02-D2 post-merge fix (emulator smoke 2026-12-03): the takeover was refused as RELEASE_UNPROVEN / STILL_LISTED because the app asked the
 * recorder while it still held its IAudioRecord proxy (the collection ran on another thread, and the drain thread's own locals kept the proxy
 * reachable). The release must be explicit and finished BEFORE the ask: by the time the recorder is asked, the app's proxy is gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoffReceiverTakeoverOrderTest {
    private val target = HandoffReceiver.Target(FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true)
    private var alive: Thread? = null

    @After fun reset() {
        alive?.interrupt(); HandoffReceiver.setEncodeThreadForTest(null)
        HandoffReceiver.resetTakeoverForTest(); HandoffReceiver.abort(); HandoffReceiver.setHeldForTest(null, 0, false)
    }

    /** Own frame, so no local of the test keeps the proxy alive. */
    private fun holdAProxy(): WeakReference<Binder> {
        val proxy = Binder()
        HandoffReceiver.setHeldForTest(proxy, sinceMs = 1_000, live = true, keepSession = true)
        return WeakReference(proxy)
    }

    private fun hooks(onAsk: () -> Unit) = TakeoverHooks(
        resilientAvailable = { true }, recorder = { RecorderRead.OK }, callRead = { CallRead.UP }, shizukuHost = { false }, appCallRecording = { false },
        ask = { _, _, _, _, _, _ -> onAsk(); null }, stopRecorder = {}, source = "voice_call", token = 7L, countState = { CountState.COUNT },
        shapeReference = { ShapeReference.NONE }, resumed = { _, _ -> }, recorderTrace = { null }, line = {},
    )

    @Test
    fun `the app's proxy is collected before the recorder is asked to take over`() {
        var proxyAtAsk: Binder? = null
        var asked = false
        lateinit var weak: WeakReference<Binder>
        TakeoverSwitch.forceForTest(true) // the takeover is OFF in 2.5.2; its code keeps being tested for 2.5.3
        HandoffReceiver.callEndWaitMsForTest = 10L
        HandoffReceiver.begin(target, onCaptureEnded = {}, callUp = { true }, takeover = hooks { asked = true; proxyAtAsk = weak.get() })
        weak = holdAProxy()
        alive = Thread { try { Thread.sleep(60_000) } catch (_: InterruptedException) {} }.apply { isDaemon = true; start() }
        HandoffReceiver.setEncodeThreadForTest(alive)
        val pipe = ParcelFileDescriptor.createPipe(); HandoffReceiver.setSinkReadEndForTest(pipe[0])

        HandoffReceiver.endCaptureAndReleaseForTest(
            AudioHandoffNative.DrainExit.INVALIDATED, HandoffEarlyEnd.Outcome.REBUILD_FAILED, 1, HandoffReceiver.currentSession, EndCause.REBUILD_REFUSED,
        )

        assertEquals("the takeover must have reached the ask", true, asked)
        assertEquals("the proxy was still reachable when the recorder was asked", null, proxyAtAsk)
        assertNotNull(pipe)
    }
}
