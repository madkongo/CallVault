package com.baba.callvault.services.recording.callwatch

import android.content.Context
import android.os.Binder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.IRecorderService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** OP12 2026-12-10: right after an update the old recorder still held the watch lock and nothing armed the new one again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallWatchLockRetryTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    private fun recorder(vararg answers: String): IRecorderService {
        val b = Binder()
        return mockk(relaxed = true) {
            every { asBinder() } returns b
            every { recorderApiLevel() } returns 5
            every { armCallWatch(any(), any()) } returnsMany answers.toList()
        }
    }

    @Test fun `a busy lock is armed again until the old recorder lets it go`() {
        val svc = recorder("LOCK_BUSY", "LOCK_BUSY", "OK")
        val pauses = mutableListOf<Long>()
        val answer = CallWatchArming.armUntilLockFree(ctx, svc, held = { svc }, sleep = { pauses += it })
        assertEquals(CallWatchArming.Answer.OK, answer)
        assertEquals(listOf(1_000L, 2_000L), pauses)
        verify(exactly = 3) { svc.armCallWatch(any(), any()) }
    }

    @Test fun `a newer recorder stops the retries`() {
        val svc = recorder("LOCK_BUSY", "OK")
        val other = recorder("OK")
        val answer = CallWatchArming.armUntilLockFree(ctx, svc, held = { other }, sleep = {})
        assertEquals(CallWatchArming.Answer.LOCK_BUSY, answer)
        verify(exactly = 1) { svc.armCallWatch(any(), any()) }
    }

    @Test fun `the retries are bounded`() {
        val svc = recorder(*Array(20) { "LOCK_BUSY" })
        var total = 0L
        val answer = CallWatchArming.armUntilLockFree(ctx, svc, held = { svc }, sleep = { total += it })
        assertEquals(CallWatchArming.Answer.LOCK_BUSY, answer)
        assertEquals(60_000L, total)
    }
}
