package com.baba.callvault.server

import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
 * from startVoipRecording2 while the same recorder kept recording carrier calls (no fd passed). The journal fd is the only new one and
 * the only one opened O_APPEND. A start that fails in the binder while the recorder still answers and says it is NOT capturing goes
 * down a ladder: the journal without O_APPEND, then no journal, then the failure. The rung that reached the recorder is remembered per
 * binder. Never a further start while the recorder is, or may be, capturing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderJournalRefusedTest {
    @After fun reset() { RecorderApiLevel.clearForTest(); JournalRefused.clearForTest() }

    private val dead = DeadObjectException("Transaction failed on small parcel")

    private fun fd(): ParcelFileDescriptor = ParcelFileDescriptor.open(java.io.File.createTempFile("jnl", ".cvj"), ParcelFileDescriptor.MODE_WRITE_ONLY)

    private fun binder(pings: Boolean): IBinder = mockk(relaxed = true) { every { pingBinder() } returns pings }

    /** The fds whose append flag the fake cleared; a phone that refuses only O_APPEND accepts exactly these. */
    private val dropped = HashSet<ParcelFileDescriptor>()
    private var dropWorks = true
    private val drop: (ParcelFileDescriptor) -> Boolean = { if (dropWorks) { dropped += it; true } else false }

    private fun service(b: IBinder = binder(true), refusesNoAppendToo: Boolean = false, recording: () -> Boolean = { false }): IRecorderService = mockk(relaxed = true) {
        every { asBinder() } returns b
        every { recorderApiLevel() } returns 1
        every { isRecording() } answers { recording() }
        every { startVoipRecording2(any(), any(), any(), any()) } answers { if (!refusesNoAppendToo && arg<ParcelFileDescriptor>(3) in dropped) true else throw dead }
        every { startRecording2(any(), any(), any(), any(), any()) } answers { if (!refusesNoAppendToo && arg<ParcelFileDescriptor>(4) in dropped) Unit else throw dead }
        every { startVoipRecording(any(), any(), any()) } returns true
    }

    private val tierFailedAppend = "journal: the start with the journal did not reach the recorder (DeadObjectException); the recorder answers and is not capturing, so one start with the journal reopened without append"
    private val tierFailedNoAppend = "journal: the start with the journal reopened without append did not reach the recorder (DeadObjectException); the recorder answers and is not capturing, so one start without the journal"

    @Test
    fun `voip - an O_APPEND refusal - the journal reopened without append reaches the recorder, remembered, the copy closed`() {
        val s = service()
        val lines = ArrayList<String>()
        val j = fd()
        assertTrue(RecorderStart.voip(s, "aac", 64_000, null, j, drop) { lines += it.render() })
        verify(exactly = 2) { s.startVoipRecording2(any(), any(), any(), any()) }
        verify(exactly = 0) { s.startVoipRecording(any(), any(), any()) }
        assertEquals(listOf(tierFailedAppend, "journal: the start with the journal reopened without append reached the recorder (started=true); this recorder is sent that from now on"), lines)
        assertFalse(j.fileDescriptor.valid())

        val next = ArrayList<String>()
        assertTrue(RecorderStart.voip(s, "aac", 64_000, null, fd(), drop) { next += it.render() })
        verify(exactly = 3) { s.startVoipRecording2(any(), any(), any(), any()) }
        assertEquals(listOf("journal: this recorder is sent the journal reopened without append (learned on an earlier start)"), next)
    }

    @Test
    fun `voip - every journal refused - one start without it, remembered, the next start skips the journal at once`() {
        val s = service(refusesNoAppendToo = true)
        val lines = ArrayList<String>()
        assertTrue(RecorderStart.voip(s, "aac", 64_000, null, fd(), drop) { lines += it.render() })
        verify(exactly = 2) { s.startVoipRecording2(any(), any(), any(), any()) }
        verify(exactly = 1) { s.startVoipRecording("aac", 64_000, null) }
        assertEquals(
            listOf(tierFailedAppend, tierFailedNoAppend, "journal: the start without the journal reached the recorder (started=true); this recorder is sent that from now on"),
            lines,
        )
        val next = ArrayList<String>()
        val j = fd()
        assertTrue(RecorderStart.voip(s, "aac", 64_000, null, j, drop) { next += it.render() })
        verify(exactly = 2) { s.startVoipRecording2(any(), any(), any(), any()) }
        verify(exactly = 2) { s.startVoipRecording(any(), any(), any()) }
        assertEquals(listOf("journal: this recorder is sent no journal (learned on an earlier start)"), next)
        assertFalse(j.fileDescriptor.valid())
    }

    @Test
    fun `voip - the append flag cannot be cleared - straight to the start without the journal`() {
        dropWorks = false
        val s = service()
        val lines = ArrayList<String>()
        assertTrue(RecorderStart.voip(s, "aac", 64_000, null, fd(), drop) { lines += it.render() })
        verify(exactly = 1) { s.startVoipRecording2(any(), any(), any(), any()) }
        verify(exactly = 1) { s.startVoipRecording(any(), any(), any()) }
        assertEquals("journal: the append flag could not be cleared; this start goes without the journal", lines[1])
    }

    @Test
    fun `voip - a new recorder binder tries the plain journal again`() {
        RecorderStart.voip(service(refusesNoAppendToo = true), "aac", 64_000, null, fd(), drop) {}
        val fresh = service()
        val lines = ArrayList<String>()
        RecorderStart.voip(fresh, "aac", 64_000, null, fd(), drop) { lines += it.render() }
        assertEquals(tierFailedAppend, lines.first())
    }

    @Test
    fun `voip - the recorder does not answer - no further start, the failure goes on as before`() {
        val s = service(binder(pings = false))
        val lines = ArrayList<String>()
        assertThrows { RecorderStart.voip(s, "aac", 64_000, null, fd(), drop) { lines += it.render() } }
        verify(exactly = 1) { s.startVoipRecording2(any(), any(), any(), any()) }
        verify(exactly = 0) { s.startVoipRecording(any(), any(), any()) }
        verify(exactly = 0) { s.isRecording() }
        assertEquals(listOf("journal: the start with the journal did not reach the recorder (DeadObjectException); not retried: the recorder does not answer"), lines)
    }

    @Test
    fun `voip - the recorder says it is capturing - no further start`() {
        val s = service(recording = { true })
        val lines = ArrayList<String>()
        assertThrows { RecorderStart.voip(s, "aac", 64_000, null, fd(), drop) { lines += it.render() } }
        verify(exactly = 1) { s.startVoipRecording2(any(), any(), any(), any()) }
        verify(exactly = 0) { s.startVoipRecording(any(), any(), any()) }
        assertEquals(listOf("journal: the start with the journal did not reach the recorder (DeadObjectException); not retried: the recorder says a capture is running"), lines)
    }

    @Test
    fun `voip - whether the recorder captures cannot be read - unknown, no further start`() {
        val s = service(recording = { throw DeadObjectException() })
        val lines = ArrayList<String>()
        assertThrows { RecorderStart.voip(s, "aac", 64_000, null, fd(), drop) { lines += it.render() } }
        verify(exactly = 1) { s.startVoipRecording2(any(), any(), any(), any()) }
        verify(exactly = 0) { s.startVoipRecording(any(), any(), any()) }
        assertEquals(listOf("journal: the start with the journal did not reach the recorder (DeadObjectException); not retried: whether the recorder is capturing could not be read"), lines)
    }

    @Test
    fun `voip - the recorder starts capturing between rungs - the ladder stops there`() {
        var reads = 0
        val s = service(refusesNoAppendToo = true, recording = { reads++ > 0 })
        assertThrows { RecorderStart.voip(s, "aac", 64_000, null, fd(), drop) {} }
        verify(exactly = 2) { s.startVoipRecording2(any(), any(), any(), any()) }
        verify(exactly = 0) { s.startVoipRecording(any(), any(), any()) }
    }

    @Test
    fun `voip - the start without the journal fails too - thrown, nothing remembered, never a fourth start`() {
        val s = service(refusesNoAppendToo = true)
        every { s.startVoipRecording(any(), any(), any()) } throws DeadObjectException()
        val lines = ArrayList<String>()
        assertThrows { RecorderStart.voip(s, "aac", 64_000, null, fd(), drop) { lines += it.render() } }
        verify(exactly = 2) { s.startVoipRecording2(any(), any(), any(), any()) }
        verify(exactly = 1) { s.startVoipRecording(any(), any(), any()) }
        assertEquals("journal: the start without the journal failed too (DeadObjectException); the journal was not the cause, nothing more is tried", lines.last())
        assertFalse(JournalRefused.isRemembered(s.asBinder()))
    }

    @Test
    fun `voip - a plain false from the journal start is still a refusal, never a second start`() {
        val s = service()
        every { s.startVoipRecording2(any(), any(), any(), any()) } returns false
        assertFalse(RecorderStart.voip(s, "aac", 64_000, null, fd(), drop) {})
        verify(exactly = 1) { s.startVoipRecording2(any(), any(), any(), any()) }
        verify(exactly = 0) { s.startVoipRecording(any(), any(), any()) }
        verify(exactly = 0) { s.isRecording() }
    }

    @Test
    fun `carrier - the same ladder, and what reached the recorder is remembered`() {
        val s = service(refusesNoAppendToo = true)
        val lines = ArrayList<String>()
        val j = fd()
        RecorderStart.recording(s, "voice_call", "aac", 64_000, null, j, drop) { lines += it.render() }
        verify(exactly = 2) { s.startRecording2(any(), any(), any(), any(), any()) }
        verify(exactly = 1) { s.startRecording("voice_call", "aac", 64_000, null) }
        assertEquals("journal: the start without the journal reached the recorder (started=true); this recorder is sent that from now on", lines.last())
        assertFalse(j.fileDescriptor.valid())
        RecorderStart.recording(s, "voice_call", "aac", 64_000, null, fd(), drop) {}
        verify(exactly = 2) { s.startRecording2(any(), any(), any(), any(), any()) }
        verify(exactly = 2) { s.startRecording(any(), any(), any(), any()) }
    }

    @Test
    fun `carrier - the recorder is capturing - no further start`() {
        val s = service(recording = { true })
        assertThrows { RecorderStart.recording(s, "voice_call", "aac", 64_000, null, fd(), drop) {} }
        verify(exactly = 1) { s.startRecording2(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { s.startRecording(any(), any(), any(), any()) }
    }

    @Test
    fun `a local binder (the real Binder class) that answers goes down the ladder`() {
        val s = service(Binder())
        assertTrue(RecorderStart.voip(s, "aac", 64_000, null, fd(), drop) {})
    }

    @Test
    fun `the real append drop clears O_APPEND and leaves the offset at the end, so a sequential writer continues after the preamble`() {
        val file = java.io.File.createTempFile("jnl", ".cvj").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_APPEND)
        assertTrue(JournalAppend.drop(pfd))
        val flags = android.system.Os.fcntlInt(pfd.fileDescriptor, android.system.OsConstants.F_GETFL, 0)
        assertEquals(0, flags and android.system.OsConstants.O_APPEND)
        ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { it.write(byteArrayOf(4, 5)) }
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), file.readBytes())
    }

    private fun assertThrows(block: () -> Unit) {
        try { block(); fail("expected the start to throw") } catch (_: android.os.RemoteException) { }
    }
}
