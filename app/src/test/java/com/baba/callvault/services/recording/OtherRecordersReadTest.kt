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
import org.junit.Assert.assertNull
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
        RecorderConnection.forceClear("test setup")
        BoundedCall.forgetForTest()
    }

    @After
    fun tearDown() = RecorderConnection.forceClear("test teardown")

    @Test
    fun `the read asks the recorder for the audio record state and names the other app`() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("audio_record_state", any()) } returns
            "11-24 13:00:02:100 rec start riid:101 uid:10188 session:1234 src:VOICE_CALL not silenced pack:com.google.android.dialer"
        RecorderConnection.onBinderReceived(recorder)
        val start = LocalDateTime.of(2026, 11, 24, 13, 0, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

        val found = OtherRecorders.read(context, callStartMs = start, nowMs = start + 60_000L, zone = ZoneOffset.UTC)

        assertEquals(listOf("com.google.android.dialer"), found)
    }

    @Test
    fun `no recorder to ask is unknown, not an empty list`() {
        assertNull(OtherRecorders.read(context, callStartMs = 1L, nowMs = 2L))
    }
}
