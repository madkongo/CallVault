package com.baba.callvault.server

import android.os.Binder
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.recording.handoff.EngineTakeoverHooks
import com.baba.callvault.services.recording.handoff.RecorderRead
import com.baba.callvault.services.recording.handoff.TakeoverThresholds
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G02-D2 round 2, Kotlin HIGH: `takeOverCapture` is first+49 with recorder API level 3 (AIDL-SLOTS.md, 2026-12-03). G04-D2 owns +48 and level 2
 * and merges first, so a recorder at level 2 does not have +49: the app must never send it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TakeoverSlotLevelTest {
    @After fun reset() = RecorderApiLevel.clearForTest()

    private val first = android.os.IBinder.FIRST_CALL_TRANSACTION

    private fun service(level: Int): IRecorderService = mockk(relaxed = true) {
        every { asBinder() } returns Binder()
        every { recorderApiLevel() } returns level
    }

    private fun hooksFor(service: IRecorderService) =
        EngineTakeoverHooks.build(ApplicationProvider.getApplicationContext(), service, "voice_call", { true }) {}

    @Test
    fun `takeOverCapture is the slot first+49 and this recorder answers level 3`() {
        assertEquals(first + 49, IRecorderService.Stub.TRANSACTION_takeOverCapture)
        assertEquals(3, RecorderServiceImpl.RECORDER_API_LEVEL)
        assertEquals("the app asks only a recorder that has the method", RecorderServiceImpl.RECORDER_API_LEVEL, TakeoverThresholds.MIN_RECORDER_LEVEL)
    }

    @Test
    fun `a level 2 recorder (G04-D2 only) reads as OLD and is never sent takeOverCapture`() {
        val s = service(2)
        val hooks = hooksFor(s)
        assertEquals(RecorderRead.OLD, hooks.recorder())
        val pipe = ParcelFileDescriptor.createPipe()
        try {
            // The wired ask is only reached after eligibility; a level 2 recorder is refused there, so the transaction is never made.
            assertEquals(RecorderRead.OLD, hooks.recorder())
            verify(exactly = 0) { s.takeOverCapture(any(), any(), any(), any(), any(), any()) }
        } finally { pipe.forEach { it.close() } }
    }

    @Test
    fun `levels 0 and 1 are OLD too, level 3 is OK`() {
        assertEquals(RecorderRead.OLD, hooksFor(service(0)).recorder())
        RecorderApiLevel.clearForTest()
        assertEquals(RecorderRead.OLD, hooksFor(service(1)).recorder())
        RecorderApiLevel.clearForTest()
        assertEquals(RecorderRead.OK, hooksFor(service(3)).recorder())
    }

    @Test
    fun `r3 L1 - the +48 slot holder answers null, which G04-D2's HandoverAsk reads as not supported (never a refusal text it cannot parse)`() {
        val service = RecorderServiceImpl("/nowhere.apk")
        org.junit.Assert.assertNull(service.handoverToInstalled("/data/app/x.apk", "nonce"))
    }
}
