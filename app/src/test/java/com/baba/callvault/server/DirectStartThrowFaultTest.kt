package com.baba.callvault.server

import android.os.ParcelFileDescriptor
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.server.DebugFaults.Fault
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G13-D1 (PIN-2): `direct_start_throw` makes the direct start refuse, so the recorder takes its scrcpy fallback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DirectStartThrowFaultTest {

    @After fun tearDown() { DebugFaults.readForTest = null }

    private fun session(): Pair<DirectAudioRecorderSession, ParcelFileDescriptor> {
        val f = File.createTempFile("direct-fault", ".ogg").apply { deleteOnExit() }
        val fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_WRITE)
        return DirectAudioRecorderSession(ScrcpyAudioSource.MIC, ScrcpyAudioCodec.OPUS, 24_000, fd) to fd
    }

    @Test
    fun `the fault is read from the property`() {
        val s = DebugFaults.parse("direct_start_throw", debug = true)
        assertTrue(s.has(Fault.DIRECT_START_THROW))
        assertFalse(DebugFaults.parse("direct_start_throw", debug = false).has(Fault.DIRECT_START_THROW))
    }

    @Test
    fun `with the fault the direct start throws a fixed message and the route reads as a scrcpy fallback`() {
        DebugFaults.readForTest = { "direct_start_throw" }
        val (direct, fd) = session()
        val failure = runCatching { direct.start() }.exceptionOrNull()
        assertNotNull("direct start did not throw", failure)
        assertTrue(failure is IllegalStateException)
        assertEquals("debug fault: direct start refused", failure!!.message)
        assertTrue(CaptureRoute.scrcpyAfterDirectFailure(failure).startsWith("path=scrcpy (direct failed: IllegalStateException"))
        assertTrue("the fd must stay open for the scrcpy fallback", fd.fileDescriptor.valid())
    }

    @Test
    fun `without the fault the start does not throw the fault message`() {
        DebugFaults.readForTest = { null }
        val (direct, _) = session()
        val failure = runCatching { direct.start() }.exceptionOrNull()
        assertFalse("debug fault: direct start refused" == failure?.message)
    }
}
