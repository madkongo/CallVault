package com.baba.callvault.media.journal

import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #561: Samsung One UI 9 and the OP12 refuse to pass an O_APPEND app-file fd to the recorder (shell uid), so the binder start
 * failed and the app call was lost. The journal fd is never O_APPEND; the preamble is written through it, so a sequential writer on the
 * same fd (the recorder) continues after the preamble.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class JournalFilesTest {
    @Test
    fun `a sequential writer on the journal fd continues after the preamble`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val recording = java.io.File.createTempFile("rec", ".m4a")
        val pfd = requireNotNull(JournalFiles.open(context, recording, "audio/mp4a-latm", elapsed = 5L))
        ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { it.write(byteArrayOf(7, 8)) }
        val bytes = AacJournal.fileFor(recording).readBytes()
        val preamble = AacJournal.preamble(-1, 5L)
        assertEquals(preamble.size + 2, bytes.size)
        assertArrayEquals(byteArrayOf(7, 8), bytes.copyOfRange(preamble.size, bytes.size))
        assertEquals(5L, AacJournal.read(bytes, 0L).preambleElapsedMs)
    }

    /** Robolectric's fds carry no real O_APPEND, so the open mode is checked in the source; the sample shows the check can trip. */
    @Test
    fun `the journal is never opened with MODE_APPEND`() {
        fun appends(src: String) = Regex("""MODE_APPEND""").containsMatchIn(src.lines().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }.joinToString("\n"))
        assertTrue(appends("pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_APPEND)"))
        val src = java.io.File(com.baba.callvault.guards.GuardKit.mainRoot, "media/journal/JournalFiles.kt").readText()
        assertFalse(appends(src))
    }
}
