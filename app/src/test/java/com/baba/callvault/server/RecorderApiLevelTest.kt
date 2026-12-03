package com.baba.callvault.server

import android.os.Binder
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** E1, r2 L1: the old recorder reads 0 through the real proxy, the method is chosen up front, never retried, and a throw is not cached. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderApiLevelTest {
    @After fun reset() = RecorderApiLevel.clearForTest()

    @Test
    fun `an old recorder (unknown transaction, the real onTransact default) reads level 0 through the proxy`() {
        val oldRemote = Binder() // knows no IRecorderService transaction: onTransact returns false, the reply stays empty
        val proxy = IRecorderService.Stub.asInterface(oldRemote)
        assertEquals(0, RecorderApiLevel.of(proxy) {})
    }

    @Test
    fun `this recorder answers 3 (takeOverCapture exists after G04-D2's handoverToInstalled, G02-D2)`() {
        assertEquals(RecorderServiceImpl.RECORDER_API_LEVEL, 3)
        assertTrue("a level-3 recorder still has the level-2 method the app asks for", RecorderServiceImpl.RECORDER_API_LEVEL >= HandoverAsk.MIN_LEVEL)
    }

    private fun fd(): ParcelFileDescriptor = ParcelFileDescriptor.open(java.io.File.createTempFile("jnl", ".cvj"), ParcelFileDescriptor.MODE_WRITE_ONLY)

    private fun service(level: () -> Int): IRecorderService = mockk(relaxed = true) {
        every { asBinder() } returns Binder()
        every { recorderApiLevel() } answers { level() }
    }

    @Test
    fun `level 0 - the old method is chosen up front, the new one never called, the journal copy closed`() {
        val s = service { 0 }
        val lines = ArrayList<String>()
        val j = fd()
        RecorderStart.recording(s, "voice_call", "aac", 64_000, null, j) { lines += it.render() }
        verify(exactly = 1) { s.startRecording("voice_call", "aac", 64_000, null) }
        verify(exactly = 0) { s.startRecording2(any(), any(), any(), any(), any()) }
        assertEquals(listOf("journal: off reason=old_recorder"), lines)
        assertFalse(j.fileDescriptor.valid())
    }

    @Test
    fun `a false from startVoipRecording2 is a real refusal - no retry, the old method never called`() {
        val s = service { 1 }
        every { s.startVoipRecording2(any(), any(), any(), any()) } returns false
        val started = RecorderStart.voip(s, "aac", 64_000, null, fd()) {}
        assertFalse(started)
        verify(exactly = 1) { s.startVoipRecording2(any(), any(), any(), any()) }
        verify(exactly = 0) { s.startVoipRecording(any(), any(), any()) }
    }

    @Test
    fun `a probe that throws means the old method for this start only, nothing cached, the next start asks again`() {
        var calls = 0
        val s = service { calls++; if (calls == 1) throw android.os.RemoteException("busy") else 1 }
        val lines = ArrayList<String>()
        RecorderStart.recording(s, "voice_call", "aac", 64_000, null, fd()) { lines += it.render() }
        verify(exactly = 1) { s.startRecording(any(), any(), any(), any()) }
        RecorderStart.recording(s, "voice_call", "aac", 64_000, null, fd()) { lines += it.render() }
        verify(exactly = 1) { s.startRecording2(any(), any(), any(), any(), any()) }
        assertEquals(2, calls)
    }

    @Test
    fun `a real reading is cached per binder - a reconnect probes again`() {
        var calls = 0
        val binder = Binder()
        val s = mockk<IRecorderService>(relaxed = true) { every { asBinder() } returns binder; every { recorderApiLevel() } answers { calls++; 1 } }
        RecorderApiLevel.of(s) {}; RecorderApiLevel.of(s) {}
        assertEquals(1, calls)
        val reconnected = service { calls++; 1 }
        RecorderApiLevel.of(reconnected) {}
        assertEquals(2, calls)
    }

    @Test
    fun `no journal (Opus) - the old method, no probe`() {
        val s = service { error("never probed") }
        RecorderStart.recording(s, "voice_call", "opus", 32_000, null, null) {}
        verify(exactly = 1) { s.startRecording(any(), any(), any(), any()) }
    }

    @Test
    fun `the onDaemonReady prefetch caches a real reading, so the start pays no probe`() {
        var calls = 0
        val s = service { calls++; 1 }
        RecorderApiLevel.prefetch(s) {}
        assertEquals(1, calls)
        RecorderStart.recording(s, "voice_call", "aac", 64_000, null, fd()) {}
        assertEquals(1, calls)
        verify(exactly = 1) { s.startRecording2(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a prefetch that throws caches nothing - the start probes again`() {
        var calls = 0
        val s = service { calls++; if (calls == 1) throw android.os.RemoteException("busy") else 1 }
        RecorderApiLevel.prefetch(s) {}
        RecorderStart.recording(s, "voice_call", "aac", 64_000, null, fd()) {}
        assertEquals(2, calls)
    }
}
