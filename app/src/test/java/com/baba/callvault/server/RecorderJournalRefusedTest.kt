package com.baba.callvault.server

import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #561: on a Samsung S25 Ultra after its December update every app-call start failed with "Transaction failed on small parcel"
 * from startVoipRecording2 while the same recorder kept recording carrier calls (no fd passed). A start that fails in the binder while
 * the recorder still answers and says it is NOT capturing is tried ONCE without the journal; a recorder that took it is remembered per
 * binder. Never a second start while the recorder is, or may be, capturing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderJournalRefusedTest {
    @After fun reset() { RecorderApiLevel.clearForTest(); JournalRefused.clearForTest() }

    private val dead = DeadObjectException("Transaction failed on small parcel")

    private fun fd(): ParcelFileDescriptor = ParcelFileDescriptor.open(java.io.File.createTempFile("jnl", ".cvj"), ParcelFileDescriptor.MODE_WRITE_ONLY)

    private fun binder(pings: Boolean): IBinder = mockk(relaxed = true) { every { pingBinder() } returns pings }

    private fun service(b: IBinder = binder(true), recording: () -> Boolean = { false }): IRecorderService = mockk(relaxed = true) {
        every { asBinder() } returns b
        every { recorderApiLevel() } returns 1
        every { isRecording() } answers { recording() }
        every { startVoipRecording2(any(), any(), any(), any()) } throws dead
        every { startRecording2(any(), any(), any(), any(), any()) } throws dead
        every { startVoipRecording(any(), any(), any()) } returns true
    }

    private val failed = "journal: the start with the journal did not reach the recorder (DeadObjectException); the recorder answers and is not capturing, so one start without it"
    private val worked = "journal: the start without the journal reached the recorder (started=true); this recorder is sent no journal from now on"

    @Test
    fun `voip - a binder failure with the journal, recorder alive and idle - one start without it, said, the journal copy closed`() {
        val s = service()
        val lines = ArrayList<String>()
        val j = fd()
        assertTrue(RecorderStart.voip(s, "aac", 64_000, null, j) { lines += it.render() })
        verify(exactly = 1) { s.startVoipRecording2(any(), any(), any(), any()) }
        verify(exactly = 1) { s.startVoipRecording("aac", 64_000, null) }
        assertEquals(listOf(failed, worked), lines)
        assertFalse(j.fileDescriptor.valid())
    }

    @Test
    fun `voip - the next start on the same recorder skips the journal at once and says so`() {
        val s = service()
        RecorderStart.voip(s, "aac", 64_000, null, fd()) {}
        val lines = ArrayList<String>()
        val j = fd()
        assertTrue(RecorderStart.voip(s, "aac", 64_000, null, j) { lines += it.render() })
        verify(exactly = 1) { s.startVoipRecording2(any(), any(), any(), any()) }
        verify(exactly = 2) { s.startVoipRecording(any(), any(), any()) }
        assertEquals(listOf("journal: off reason=refused_by_this_recorder"), lines)
        assertFalse(j.fileDescriptor.valid())
    }

    @Test
    fun `voip - a new recorder binder is sent the journal again`() {
        RecorderStart.voip(service(), "aac", 64_000, null, fd()) {}
        val fresh = service()
        RecorderStart.voip(fresh, "aac", 64_000, null, fd()) {}
        verify(exactly = 1) { fresh.startVoipRecording2(any(), any(), any(), any()) }
    }

    @Test
    fun `voip - the recorder does not answer - no second start, the failure goes on as before`() {
        val s = service(binder(pings = false))
        val lines = ArrayList<String>()
        assertThrows { RecorderStart.voip(s, "aac", 64_000, null, fd()) { lines += it.render() } }
        verify(exactly = 0) { s.startVoipRecording(any(), any(), any()) }
        verify(exactly = 0) { s.isRecording() }
        assertEquals(listOf("journal: the start with the journal did not reach the recorder (DeadObjectException); not retried: the recorder does not answer"), lines)
    }

    @Test
    fun `voip - the recorder says it is capturing - no second start`() {
        val s = service(recording = { true })
        val lines = ArrayList<String>()
        assertThrows { RecorderStart.voip(s, "aac", 64_000, null, fd()) { lines += it.render() } }
        verify(exactly = 0) { s.startVoipRecording(any(), any(), any()) }
        assertEquals(listOf("journal: the start with the journal did not reach the recorder (DeadObjectException); not retried: the recorder says a capture is running"), lines)
    }

    @Test
    fun `voip - whether the recorder captures cannot be read - unknown, no second start`() {
        val s = service(recording = { throw DeadObjectException() })
        val lines = ArrayList<String>()
        assertThrows { RecorderStart.voip(s, "aac", 64_000, null, fd()) { lines += it.render() } }
        verify(exactly = 0) { s.startVoipRecording(any(), any(), any()) }
        assertEquals(listOf("journal: the start with the journal did not reach the recorder (DeadObjectException); not retried: whether the recorder is capturing could not be read"), lines)
    }

    @Test
    fun `voip - the start without the journal fails too - thrown, nothing remembered, never a third start`() {
        val s = service()
        every { s.startVoipRecording(any(), any(), any()) } throws DeadObjectException()
        val lines = ArrayList<String>()
        assertThrows { RecorderStart.voip(s, "aac", 64_000, null, fd()) { lines += it.render() } }
        verify(exactly = 1) { s.startVoipRecording2(any(), any(), any(), any()) }
        verify(exactly = 1) { s.startVoipRecording(any(), any(), any()) }
        assertEquals("journal: the start without the journal failed too (DeadObjectException); the journal was not the cause, nothing more is tried", lines.last())
        assertFalse(JournalRefused.isRemembered(s.asBinder()))
    }

    @Test
    fun `voip - a plain false from the journal start is still a refusal, never a second start`() {
        val s = service()
        every { s.startVoipRecording2(any(), any(), any(), any()) } returns false
        assertFalse(RecorderStart.voip(s, "aac", 64_000, null, fd()) {})
        verify(exactly = 0) { s.startVoipRecording(any(), any(), any()) }
        verify(exactly = 0) { s.isRecording() }
    }

    @Test
    fun `carrier - a binder failure with the journal, recorder alive and idle - one start without it, remembered`() {
        val s = service()
        val lines = ArrayList<String>()
        val j = fd()
        RecorderStart.recording(s, "voice_call", "aac", 64_000, null, j) { lines += it.render() }
        verify(exactly = 1) { s.startRecording2(any(), any(), any(), any(), any()) }
        verify(exactly = 1) { s.startRecording("voice_call", "aac", 64_000, null) }
        assertEquals(listOf(failed, worked), lines)
        assertFalse(j.fileDescriptor.valid())
        RecorderStart.recording(s, "voice_call", "aac", 64_000, null, fd()) {}
        verify(exactly = 1) { s.startRecording2(any(), any(), any(), any(), any()) }
        verify(exactly = 2) { s.startRecording(any(), any(), any(), any()) }
    }

    @Test
    fun `carrier - the recorder is capturing - no second start`() {
        val s = service(recording = { true })
        assertThrows { RecorderStart.recording(s, "voice_call", "aac", 64_000, null, fd()) {} }
        verify(exactly = 0) { s.startRecording(any(), any(), any(), any()) }
    }

    @Test
    fun `a local binder (the real Binder class) that answers is retried`() {
        assertTrue(RecorderStart.voip(service(Binder()), "aac", 64_000, null, fd()) {})
    }

    private fun assertThrows(block: () -> Unit) {
        try { block(); fail("expected the start to throw") } catch (_: android.os.RemoteException) { }
    }
}
