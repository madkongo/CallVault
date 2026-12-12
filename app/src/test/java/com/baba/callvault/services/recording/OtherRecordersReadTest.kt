package com.baba.callvault.services.recording

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #410 (G8): the read the recording service makes during the call, through the real recorder binder call. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OtherRecordersReadTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        BoundedCall.forgetForTest()
    }

    @After
    fun tearDown() = RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)

    @Test
    fun `the read asks the recorder for the audio record state and names the other app`() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("audio_recording_clients", any()) } returns
            "11-24 13:00:02:100 rec start riid:101 uid:10188 session:1234 src:VOICE_CALL not silenced pack:com.google.android.dialer"
        RecorderConnection.onBinderReceived(recorder)
        val start = LocalDateTime.of(2026, 11, 24, 13, 0, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

        val found = OtherRecorders.read(context, callStartMs = start, nowMs = start + 60_000L, zone = ZoneOffset.UTC)

        assertEquals(OtherRecorders.Outcome.Read(listOf("com.google.android.dialer")), found)
    }

    @Test
    fun `no recorder, an empty answer and a throwing read are three different outcomes`() {
        assertEquals(OtherRecorders.Outcome.NoRecorder, OtherRecorders.read(context, callStartMs = 1L, nowMs = 2L))
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("audio_recording_clients", any()) } returns null
        RecorderConnection.onBinderReceived(recorder)
        assertEquals(OtherRecorders.Outcome.Empty, OtherRecorders.read(context, 1L, 2L))
        every { recorder.diagnosticDump("audio_recording_clients", any()) } throws IllegalStateException("boom")
        assertEquals(OtherRecorders.Outcome.Failed(IllegalStateException::class), OtherRecorders.read(context, 1L, 2L))
        assertTrue(OtherRecorders.describe(OtherRecorders.Outcome.Busy).toString().contains("earlier read"))
        assertTrue(OtherRecorders.describe(OtherRecorders.Outcome.TimedOut).toString().contains("in time"))
    }

    @Test
    fun `an answer from the recorder's live list is marked live and the dump's is not`() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        RecorderConnection.onBinderReceived(recorder)
        every { recorder.diagnosticDump("audio_recording_clients", any()) } returns "# live recording list"
        assertEquals(OtherRecorders.Outcome.Read(emptyList(), live = true), OtherRecorders.read(context, 1L, 2L))
        every { recorder.diagnosticDump("audio_recording_clients", any()) } returns "11-24 13:00:02:100 rec start riid:1 uid:10188 session:1 src:VOICE_CALL not silenced pack:x.y"
        val old = OtherRecorders.read(context, 1L, 2L) as OtherRecorders.Outcome.Read
        assertEquals(false, old.live)
        assertEquals(null, old.why)
        every { recorder.diagnosticDump("audio_recording_clients", any()) } returns "# live list fallback: anonymised\nrec"
        val fb = OtherRecorders.read(context, 1L, 2L) as OtherRecorders.Outcome.Read
        assertEquals(false, fb.live)
        assertEquals(com.baba.callvault.server.OtherRecordersWhy.ANONYMISED, fb.why)
    }
}
